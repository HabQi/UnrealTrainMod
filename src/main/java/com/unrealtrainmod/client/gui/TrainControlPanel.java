/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui;

import com.unrealtrainmod.client.TrainDrivingClient;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.compat.ir.IrControlDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.network.payload.TrainIrControlInputPayload.Operation;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import static com.unrealtrainmod.client.gui.TrainDrivingOverlay.*;
import static com.unrealtrainmod.client.gui.theme.GuiTheme.fill;

/** Floating equipment controls for the driven vehicle. */
public final class TrainControlPanel {
    private static final int ROW_HEIGHT = 24;
    private record Pending(float value, long sequence, int tick) {}
    private static final Map<String, Pending> pending = new HashMap<>();
    private static VehicleDefinition stock;
    private static IrVehicleDefinition definition = IrVehicleDefinition.NONE;
    private static UUID vehicle;
    private static Language language;
    private static List<IrControlDefinition> all = List.of(), rows = List.of();
    private static List<TrainRtmControlRow> rtmRows = List.of();
    private static EditBox search;
    private static String query = "", dragging;
    private static boolean expanded, dirty, scrollDragging, heldButton;
    private static double scrollGrab;
    private static int offset, ticks;
    private static float target, sent;

    private TrainControlPanel() {}

    static Component text(String key, Object... args) {
        return Component.translatable("gui.unrealtrainmod.driving.ir." + key, args);
    }

    private static void refresh() {
        var entity = TrainDrivingClient.riddenVehicle();
        var next = entity == null ? null : VehicleCatalog.find(entity.getModelId());
        var id = entity == null ? null : entity.getUUID();
        if (next != stock || !Objects.equals(id, vehicle)) {
            reset();
            stock = next;
            definition = stock == null ? IrVehicleDefinition.NONE : stock.ir();
            vehicle = id;
            if (rtm()) rtmRows = TrainRtmControlRow.forVehicle(entity, stock);
            else all = definition.controls().values().stream().filter(control -> !control.readOnly())
                    .sorted(Comparator.comparing(IrControlDefinition::group)).toList();
            dirty = true;
        }
        if (dirty || language != Language.getInstance()) {
            language = Language.getInstance();
            String filter = query.toLowerCase(Locale.ROOT);
            rows = all.stream().filter(control -> (control.label() + " " + control.group())
                    .toLowerCase(Locale.ROOT).contains(filter)).toList();
            dirty = false;
        }
    }

    private static boolean rtm() { return stock != null && stock.rtmControls() != null; }
    static boolean hasSearch() { return !rtm(); }
    private static int rowCount() { return rtm() ? rtmRows.size() : rows.size(); }
    public static boolean available() { refresh(); return !all.isEmpty() || !rtmRows.isEmpty(); }
    public static boolean expanded() { return expanded; }

    static Component hint() {
        if (!available()) return text("unavailable");
        return rtm() ? TrainRtmControlRow.text("hint") : text("hint");
    }

    public static void toggle() {
        if (!available()) return;
        finishDrag();
        expanded = !expanded;
        if (!expanded && Minecraft.getInstance().screen instanceof TrainControlPanelScreen screen) screen.closeInput();
    }

    private static Box bounds() { return TrainDrivingOverlay.controlPanelBounds(); }
    private static Box list() {
        var box = bounds();
        int top = hasSearch() ? 34 : 17;
        return new Box(box.x() + 4, box.y() + top, box.width() - 8, Math.max(0, box.height() - top - 6));
    }
    private static int visibleRows() { return list().height() / ROW_HEIGHT; }
    private static Box scrollbar() {
        var box = list();
        int count = visibleRows();
        int total = rowCount();
        if (count == 0 || total <= count) return null;
        int height = Math.max(6, box.height() * count / total);
        int y = box.y() + (box.height() - height) * offset / (total - count);
        return new Box(box.x() + box.width() - 3, y, 2, height);
    }
    private static Box row(int index) {
        var box = list();
        return new Box(box.x(), box.y() + index * ROW_HEIGHT, box.width() - 5, ROW_HEIGHT - 2);
    }
    private static Box action(Box row) {
        return new Box(row.x() + 3, row.y() + 12, row.width() - 6, 10);
    }

    static EditBox searchField() {
        if (search == null) {
            search = new EditBox(Minecraft.getInstance().font, 0, 0, 100, 14, text("search"));
            search.setMaxLength(128);
            search.setHint(text("search_short"));
            search.setValue(query);
            search.setResponder(value -> {
                finishDrag();
                query = value; offset = 0; dirty = true;
            });
        }
        var box = bounds();
        search.setX(box.x() + 4); search.setY(box.y() + 16); search.setWidth(box.width() - 8);
        return search;
    }

    static boolean searching() { return search != null && search.isFocused(); }
    static void stopSearching() { if (search != null) search.setFocused(false); }
    static boolean contains(double x, double y) { return expanded && bounds().contains(x, y); }

    private static float actual(String group) {
        var entity = TrainDrivingClient.riddenVehicle();
        var snapshot = entity.irSnapshot();
        return definition.value(group, snapshot.values(), entity.runtimeState(), snapshot.frontCoupled(), snapshot.rearCoupled());
    }
    private static float value(String group) {
        if (group.equals(dragging)) return target;
        var requested = pending.get(group);
        return requested == null ? actual(group) : requested.value();
    }

    private static void request(String group, float value, boolean pulse) {
        request(group, value, pulse, Operation.CLICK);
    }

    private static void request(String group, float value, boolean pulse, Operation operation) {
        long sequence = TrainDrivingClient.sendIr(group, value, pulse, operation);
        if (!pulse && sequence >= 0) pending.put(group, new Pending(value, sequence, ticks));
    }

    public static void tick() {
        refresh(); ticks++;
        if (vehicle == null) return;
        long acknowledged = TrainDrivingClient.state().sequence();
        pending.entrySet().removeIf(entry -> ticks - entry.getValue().tick() > 40
                || (acknowledged >= entry.getValue().sequence() && actual(entry.getKey()) == entry.getValue().value()));
        if (dragging != null && target != sent) {
            request(dragging, target, false, Operation.UPDATE);
            sent = target;
        }
    }

    static void render(GuiGraphics graphics, double mouseX, double mouseY) {
        refresh();
        if (!expanded) return;
        var font = Minecraft.getInstance().font;
        var box = bounds();
        raised(graphics, box, GuiTheme.GRAPHITE, false);
        label(graphics, font, text("title"), box.x() + 5, box.y() + 4, box.width() - 10, TEXT);
        if (hasSearch()) {
            var field = searchField();
            GuiTheme.recessedPanel(graphics, field.getX() - 1, field.getY() - 1,
                    field.getWidth() + 2, field.getHeight() + 2, GuiTheme.WELL, false);
            graphics.flush();
            field.render(graphics, (int)mouseX, (int)mouseY, 0);
        }
        var list = list();
        int count = visibleRows();
        offset = Math.clamp(offset, 0, Math.max(0, rowCount() - count));
        GuiTheme.recessedPanel(graphics, list.x() - 1, list.y() - 1,
                list.width() + 2, list.height() + 2, GuiTheme.WELL, false);
        graphics.flush();
        graphics.enableScissor(list.x(), list.y(), list.x() + list.width(), list.y() + list.height());
        Component rtmTip = null;
        IrControlDefinition hovered = null;
        var entity = TrainDrivingClient.riddenVehicle();
        for (int i = 0; i < count && offset + i < rowCount(); i++) {
            var row = row(i);
            var action = action(row);
            boolean over = row.contains(mouseX, mouseY);
            fill(graphics, row.x(), row.y(), row.x() + row.width(), row.y() + row.height(), over ? GuiTheme.GRAPHITE : GuiTheme.RECESS);
            if (rtm()) {
                var tip = rtmRows.get(offset + i).render(graphics, font, row, action, entity, mouseX, mouseY);
                if (over) rtmTip = tip;
                continue;
            }
            var control = rows.get(offset + i);
            float value = value(control.group());
            int labelWidth = row.width() - 32;
            label(graphics, font, Component.literal(control.label()), row.x() + 3, row.y() + 2, labelWidth, TEXT);
            var reading = Component.literal(String.format(Locale.ROOT, "%.2f", value));
            label(graphics, font, reading, row.x() + row.width() - 27, row.y() + 2, 25, CYAN);
            switch (control.type()) {
                case TOGGLE -> button(graphics, font, action, text(value >= 0.5f ? "on" : "off"), true,
                        value >= 0.5f ? GREEN : MUTED, mouseX, mouseY);
                case PRESS -> button(graphics, font, action, text(definition.sounds().heldButton(control.group()) ? "hold" : "pulse"),
                        true, CYAN, mouseX, mouseY);
                case CONTINUOUS -> {
                    boolean grabbed = control.group().equals(dragging);
                    recessed(graphics, action, GuiTheme.WELL, grabbed);
                    int x = action.x() + Math.round(value * (action.width() - 6));
                    fill(graphics, action.x() + 3, action.y() + 4, action.x() + action.width() - 3, action.y() + 6, EDGE);
                    GuiTheme.raisedPanel(graphics, x + 1, action.y() + 1, 4, action.height() - 2, CYAN, grabbed);
                }
            }
            if (over) hovered = control;
        }
        if (rowCount() == 0) label(graphics, font, text("empty"), list.x() + 4, list.y() + 8, list.width() - 8, MUTED);
        var thumb = scrollbar();
        if (thumb != null) {
            fill(graphics, thumb.x(), thumb.y(), thumb.x() + thumb.width(), thumb.y() + thumb.height(), CYAN);
        }
        graphics.flush();
        graphics.disableScissor();
        int tipWidth = Math.min(240, Minecraft.getInstance().getWindow().getGuiScaledWidth() - 16);
        var tip = rtmTip;
        if (hovered != null) {
            tip = Component.literal(hovered.label()).append("\n" + hovered.group()).append("\n")
                    .append(text("details", text("type." + hovered.type().name().toLowerCase(Locale.ROOT)),
                            String.format(Locale.ROOT, "%.2f", value(hovered.group())),
                            String.format(Locale.ROOT, "%.2f", hovered.defaultValue())));
        } else if (box.contains(mouseX, mouseY) && mouseY < box.y() + 16) {
            tip = rtm() ? TrainRtmControlRow.text("hint") : text("visual_only");
        }
        if (tip != null) {
            graphics.flush();
            graphics.renderTooltip(font, font.split(tip, tipWidth), (int)mouseX, (int)mouseY);
        }
    }

    static boolean click(double x, double y) {
        if (!contains(x, y)) return false;
        if (hasSearch() && searchField().isMouseOver(x, y)) return true;
        var list = list();
        var thumb = scrollbar();
        if (thumb != null && new Box(list.x() + list.width() - 5, list.y(), 5, list.height()).contains(x, y)) {
            finishDrag();
            scrollDragging = true;
            scrollGrab = y >= thumb.y() && y < thumb.y() + thumb.height() ? y - thumb.y() : thumb.height() / 2.0;
            drag(x, y);
            return true;
        }
        for (int i = 0; i < visibleRows() && offset + i < rowCount(); i++) {
            var action = action(row(i));
            if (!action.contains(x, y)) continue;
            if (rtm()) {
                rtmRows.get(offset + i).click(action, x, y);
                break;
            }
            var control = rows.get(offset + i);
            switch (control.type()) {
                case TOGGLE -> request(control.group(), value(control.group()) >= 0.5f ? 0 : 1, false);
                case PRESS -> {
                    finishDrag();
                    if (definition.sounds().heldButton(control.group())) {
                        dragging = control.group(); heldButton = true;
                        target = sent = 1;
                        request(dragging, 1, false, Operation.BEGIN);
                    } else request(control.group(), 1, true);
                }
                case CONTINUOUS -> {
                    finishDrag();
                    float current = value(control.group());
                    dragging = control.group();
                    target = sent = current;
                    request(dragging, current, false, Operation.BEGIN);
                    drag(x, y);
                }
            }
            break;
        }
        return true;
    }

    public static void drag(double x, double y) {
        if (scrollDragging) {
            var list = list();
            var thumb = scrollbar();
            if (thumb == null) {
                scrollDragging = false;
                return;
            }
            int maximum = rowCount() - visibleRows();
            offset = (int)Math.clamp(Math.round((y - list.y() - scrollGrab) * maximum
                    / (list.height() - thumb.height())), 0L, (long)maximum);
            return;
        }
        if (dragging == null || heldButton) return;
        for (int i = 0; i < visibleRows() && offset + i < rows.size(); i++) if (rows.get(offset + i).group().equals(dragging)) {
            var action = action(row(i));
            target = (float)Math.clamp((x - action.x() - 3) / (action.width() - 6), 0, 1);
            break;
        }
    }

    static void finishDrag() {
        scrollDragging = false;
        if (dragging == null) return;
        request(dragging, heldButton ? 0 : target, false, Operation.END);
        dragging = null; heldButton = false;
    }

    static boolean scroll(double x, double y, double delta) {
        if (!contains(x, y)) return false;
        finishDrag();
        offset = Math.clamp(offset - (int)Math.signum(delta), 0, Math.max(0, rowCount() - visibleRows()));
        return true;
    }

    public static void rejectPending() { dragging = null; heldButton = scrollDragging = false; pending.clear(); }

    public static void reset() {
        finishDrag();
        dragging = null; heldButton = scrollDragging = false; pending.clear(); expanded = false;
        stock = null; definition = IrVehicleDefinition.NONE; vehicle = null;
        all = rows = List.of(); rtmRows = List.of(); search = null; query = ""; language = null;
        offset = ticks = 0; dirty = false;
        if (Minecraft.getInstance().screen instanceof TrainControlPanelScreen screen) screen.closeInput();
    }
}

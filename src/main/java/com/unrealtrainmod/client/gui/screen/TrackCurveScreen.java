/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.screen;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.gui.widget.AngleSlider;
import com.unrealtrainmod.client.gui.widget.GradeSlider;
import com.unrealtrainmod.client.gui.widget.HandleLengthSlider;
import com.unrealtrainmod.client.gui.widget.TrainButton;
import com.unrealtrainmod.client.gui.widget.TrainEditBox;
import com.unrealtrainmod.client.gui.widget.TrainIconButton;
import com.unrealtrainmod.client.track.ClientTrackConstruction;
import com.unrealtrainmod.client.track.ClientTurnoutConstruction;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.network.payload.TrackCurveResultPayload;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

/** Both independent pages edit one reversible local draft and are submitted together. */
public final class TrackCurveScreen extends Screen {
    private final OpenTrackCurvePayload open;
    private final boolean horizontalLocked;
    private AngleSlider angle;
    private GradeSlider grade;
    private HandleLengthSlider lengthSlider, verticalLengthSlider;
    private Button angleDecreaseLarge, angleDecreaseSmall, angleIncreaseSmall, angleIncreaseLarge;
    private Button gradeDecreaseLarge, gradeDecreaseSmall, gradeIncreaseSmall, gradeIncreaseLarge;
    private Button horizontalTab, verticalTab;
    private EditBox length, verticalLength;
    private TrainIconButton apply, reset;
    private boolean verticalPage, automatic, verticalAutomatic, pending, updating;
    private boolean horizontalEdited, verticalEdited, horizontalValid = true, verticalValid = true;
    private TrackCurveParameters parsed;
    private TrackVerticalCurveParameters parsedVertical;
    private Component status;
    private int left, top, panelWidth, panelHeight;

    public TrackCurveScreen(OpenTrackCurvePayload open) {
        super(label("title"));
        this.open = open;
        horizontalLocked = open.turnout() ? open.turnoutConnection() != null
                : ClientTrackConstruction.INSTANCE.horizontalDirected(open.start());
        automatic = open.automatic();
        verticalAutomatic = open.verticalAutomatic();
        parsed = open.initial();
        parsedVertical = open.initialVertical();
    }

    @Override
    protected void init() {
        panelWidth = Math.min(216, Math.max(150, width / 3));
        panelHeight = Math.min(272, height - 12);
        left = 6;
        top = Math.max(6, (height - panelHeight) / 2);
        double angleValue = angle == null ? parsed.angle() : angle.number();
        String lengthText = length == null ? Double.toString(parsed.length()) : length.getValue();
        double gradeValue = grade == null ? parsedVertical.grade() : grade.number();
        String verticalLengthText = verticalLength == null ? Double.toString(parsedVertical.length()) : verticalLength.getValue();
        int tabWidth = (panelWidth - 22) / 2;
        horizontalTab = addRenderableWidget(Button.builder(label("horizontal"), button -> selectPage(false))
                .bounds(left + 10, top + 38, tabWidth, 18).build(TrainButton::new));
        verticalTab = addRenderableWidget(Button.builder(label("vertical"), button -> selectPage(true))
                .bounds(left + 12 + tabWidth, top + 38, tabWidth, 18).build(TrainButton::new));
        angle = new AngleSlider(left + 50, top + 78, panelWidth - 100, angleValue, value -> horizontalChanged());
        angleDecreaseLarge = adjustmentButton(left + 10, "<<", "angle_decrease_large", () -> angle.adjust(15, false));
        angleDecreaseSmall = adjustmentButton(left + 30, "<", "angle_decrease_small", () -> angle.adjust(1, false));
        angleIncreaseSmall = adjustmentButton(angle.getRight() + 2, ">", "angle_increase_small", () -> angle.adjust(1, true));
        angleIncreaseLarge = adjustmentButton(angle.getRight() + 22, ">>", "angle_increase_large", () -> angle.adjust(15, true));
        length = field(top + 115, "length", lengthText);
        lengthSlider = new HandleLengthSlider(left + 10, top + 115, panelWidth - 90, parsed.length(),
                value -> {
                    String text = Double.toString(value);
                    if (automatic || !text.equals(length.getValue())) length.setValue(text);
                });
        lengthSlider.setTooltip(Tooltip.create(label("length_slider_hint")));
        length.setTooltip(Tooltip.create(label("length_input_hint")));
        grade = new GradeSlider(left + 50, top + 78, panelWidth - 100, gradeValue, value -> verticalChanged());
        grade.setTooltip(Tooltip.create(label("grade_slider_hint")));
        gradeDecreaseLarge = adjustmentButton(left + 10, "<<", "grade_decrease_large", () -> grade.adjust(15, false));
        gradeDecreaseSmall = adjustmentButton(left + 30, "<", "grade_decrease_small", () -> grade.adjust(1, false));
        gradeIncreaseSmall = adjustmentButton(grade.getRight() + 2, ">", "grade_increase_small", () -> grade.adjust(1, true));
        gradeIncreaseLarge = adjustmentButton(grade.getRight() + 22, ">>", "grade_increase_large", () -> grade.adjust(15, true));
        verticalLength = field(top + 115, "vertical_length", verticalLengthText);
        verticalLengthSlider = new HandleLengthSlider(left + 10, top + 115, panelWidth - 90, parsedVertical.length(),
                value -> {
                    String text = Double.toString(value);
                    if (verticalAutomatic || !text.equals(verticalLength.getValue())) verticalLength.setValue(text);
                });
        verticalLengthSlider.setTooltip(Tooltip.create(label("length_slider_hint")));
        verticalLength.setTooltip(Tooltip.create(label("length_input_hint")));
        apply = new TrainIconButton(left + 10, top + panelHeight - 74, panelWidth - 20,
                label("apply"), TrainIconButton.Icon.CONFIRM, this::submit);
        reset = new TrainIconButton(left + 10, top + panelHeight - 50, panelWidth - 20,
                label("automatic"), TrainIconButton.Icon.RESET, this::resetAutomatic);
        var cancel = new TrainIconButton(left + 10, top + panelHeight - 26, panelWidth - 20,
                CommonComponents.GUI_CANCEL, TrainIconButton.Icon.CLOSE, this::onClose);
        length.setResponder(value -> horizontalChanged());
        verticalLength.setResponder(value -> verticalChanged());
        addRenderableWidget(angleDecreaseLarge);
        addRenderableWidget(angleDecreaseSmall);
        addRenderableWidget(angle);
        addRenderableWidget(angleIncreaseSmall);
        addRenderableWidget(angleIncreaseLarge);
        addRenderableWidget(lengthSlider);
        addRenderableWidget(length);
        addRenderableWidget(gradeDecreaseLarge);
        addRenderableWidget(gradeDecreaseSmall);
        addRenderableWidget(grade);
        addRenderableWidget(gradeIncreaseSmall);
        addRenderableWidget(gradeIncreaseLarge);
        addRenderableWidget(verticalLengthSlider);
        addRenderableWidget(verticalLength);
        addRenderableWidget(apply);
        addRenderableWidget(reset);
        addRenderableWidget(cancel);
        updateWidgets();
    }

    private EditBox field(int y, String key, String value) {
        // Set the final width before the value so EditBox scrolls its cursor correctly.
        var field = new TrainEditBox(font, left + panelWidth - 74, y, 64, 18, label(key));
        field.setMaxLength(32);
        field.setValue(value);
        return field;
    }

    private static Component label(String key) {
        return Component.translatable("gui.unrealtrainmod.track_curve." + key);
    }

    private Button adjustmentButton(int x, String text, String key, Runnable action) {
        Component description = label(key);
        return Button.builder(Component.literal(text), button -> action.run())
                .bounds(x, top + 78, 18, 18).tooltip(Tooltip.create(description))
                .createNarration(supplier -> description.copy()).build(TrainButton::new);
    }

    private void selectPage(boolean vertical) {
        verticalPage = vertical;
        setFocused(null);
        updateWidgets();
    }

    private void horizontalChanged() {
        if (updating) return;
        automatic = false;
        horizontalEdited = true;
        status = null;
        try {
            parsed = new TrackCurveParameters(angle.number(), Double.parseDouble(length.getValue()));
            lengthSlider.setNumber(parsed.length());
            horizontalValid = true;
            preview();
        } catch (IllegalArgumentException exception) {
            horizontalValid = false;
        }
        updateWidgets();
    }

    private void verticalChanged() {
        if (updating) return;
        verticalAutomatic = false;
        verticalEdited = true;
        status = null;
        try {
            double gradeValue = grade.number();
            if (!open.verticalLocked() && Math.abs(gradeValue) > TrackVerticalCurveParameters.MAX_EDIT_GRADE) {
                throw new IllegalArgumentException("Grade outside editor range");
            }
            parsedVertical = new TrackVerticalCurveParameters(gradeValue,
                    Double.parseDouble(verticalLength.getValue()), parsedVertical.referenceYaw());
            verticalLengthSlider.setNumber(parsedVertical.length());
            verticalValid = true;
            preview();
        } catch (IllegalArgumentException exception) {
            verticalValid = false;
        }
        updateWidgets();
    }

    private void preview() {
        if (open.turnout()) {
            var state = ClientTurnoutConstruction.INSTANCE;
            if (!state.matches(open.dimension(), open.revision())) return;
            state.editPreview(open.endpoint(), automatic ? open.turnoutConnection() : parsed, horizontalEdited);
            if (automatic) {
                parsed = state.automaticParameters(open.endpoint());
                updating = true;
                angle.setNumber(parsed.angle());
                length.setValue(Double.toString(parsed.length()));
                lengthSlider.setNumber(parsed.length());
                updating = false;
            }
            return;
        }
        var state = ClientTrackConstruction.INSTANCE;
        state.editPreview(open.start(), automatic ? null : parsed, verticalAutomatic ? null : parsedVertical,
                horizontalEdited, verticalEdited);
        if (automatic && horizontalEdited) {
            parsed = state.previewHorizontal(open.start());
            updating = true;
            angle.setNumber(parsed.angle());
            length.setValue(Double.toString(parsed.length()));
            lengthSlider.setNumber(parsed.length());
            updating = false;
        }
        var tangent = state.endpointTangent(open.start(), open.initialVertical().referenceYaw());
        if (!verticalEdited || verticalAutomatic) {
            var effective = state.previewVertical(open.start());
            parsedVertical = effective == null ? state.defaultVerticalParameters(open.start(), open.initialVertical().referenceYaw())
                    : new TrackVerticalCurveParameters(effective.gradeAlong(tangent), effective.length(),
                            TrackVerticalCurveParameters.yaw(tangent));
            updating = true;
            grade.setNumber(parsedVertical.grade());
            verticalLength.setValue(Double.toString(parsedVertical.length()));
            verticalLengthSlider.setNumber(parsedVertical.length());
            updating = false;
        }
    }

    private void resetAutomatic() {
        updating = true;
        if (verticalPage) {
            parsedVertical = open.initialVertical();
            grade.setNumber(parsedVertical.grade());
            verticalLength.setValue(Double.toString(parsedVertical.length()));
            verticalLengthSlider.setNumber(parsedVertical.length());
            verticalAutomatic = true;
            verticalEdited = true;
            verticalValid = true;
        } else {
            angle.setNumber(open.initial().angle());
            length.setValue(Double.toString(open.initial().length()));
            lengthSlider.setNumber(open.initial().length());
            parsed = open.initial();
            automatic = true;
            horizontalEdited = true;
            horizontalValid = true;
        }
        updating = false;
        status = null;
        preview();
        updateWidgets();
    }

    private void updateWidgets() {
        apply.active = horizontalValid && verticalValid && !pending;
        reset.active = !pending;
        horizontalTab.visible = !open.turnout();
        verticalTab.visible = !open.turnout();
        horizontalTab.active = !pending && verticalPage;
        verticalTab.active = !pending && !verticalPage;
        angle.visible = !verticalPage;
        angleDecreaseLarge.visible = !verticalPage;
        angleDecreaseSmall.visible = !verticalPage;
        angleIncreaseSmall.visible = !verticalPage;
        angleIncreaseLarge.visible = !verticalPage;
        length.setVisible(!verticalPage);
        lengthSlider.visible = !verticalPage;
        grade.visible = verticalPage;
        gradeDecreaseLarge.visible = verticalPage;
        gradeDecreaseSmall.visible = verticalPage;
        gradeIncreaseSmall.visible = verticalPage;
        gradeIncreaseLarge.visible = verticalPage;
        verticalLengthSlider.visible = verticalPage;
        verticalLength.setVisible(verticalPage);
        angle.active = !pending && !horizontalLocked;
        angleDecreaseLarge.active = angle.active;
        angleDecreaseSmall.active = angle.active;
        angleIncreaseSmall.active = angle.active;
        angleIncreaseLarge.active = angle.active;
        length.setEditable(!pending);
        lengthSlider.active = !pending;
        grade.active = !pending && !open.verticalLocked();
        gradeDecreaseLarge.active = grade.active;
        gradeDecreaseSmall.active = grade.active;
        gradeIncreaseSmall.active = grade.active;
        gradeIncreaseLarge.active = grade.active;
        verticalLengthSlider.active = !pending;
        verticalLength.setEditable(!pending);
    }

    private void submit() {
        if (!apply.active) return;
        pending = true;
        status = label("pending");
        updateWidgets();
        PacketDistributor.sendToServer(new SetTrackCurvePayload(open.dimension(), open.revision(), open.editorId(),
                open.kind(), open.endpoint(), horizontalEdited, verticalEdited, automatic, parsed.angle(), parsed.length(),
                verticalAutomatic, parsedVertical.grade(), parsedVertical.length(), SetTrackCurvePayload.Input.PANEL));
    }

    public void acceptResult(TrackCurveResultPayload result) {
        if (!pending || !open.editorId().equals(result.editorId())) return;
        pending = false;
        restorePreview();
        if (result.accepted()) {
            onClose();
            return;
        }
        status = Component.translatable(result.feedback().translationKey());
        updateWidgets();
    }

    @Override
    public void tick() {
        var client = Minecraft.getInstance();
        var player = client.player;
        var level = client.level;
        boolean matches = open.turnout() ? ClientTurnoutConstruction.INSTANCE.matches(open.dimension(), open.revision())
                : ClientTrackConstruction.INSTANCE.matches(open.dimension(), open.revision());
        if (player == null || !player.isAlive() || !player.hasPermissions(2)
                || !player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())
                || level == null || !level.dimension().location().equals(open.dimension())
                || (!pending && !matches)) onClose();
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        GuiTheme.window(graphics, left, top, panelWidth, panelHeight, 36, 0xF2);
        graphics.flush();
        drawLabel(graphics, title, 10, GuiTheme.TEXT);
        drawLabel(graphics, label(open.turnout() ? "turnout_" + open.endpoint() : open.start() ? "start" : "end"), 25, GuiTheme.ACCENT);
        drawLabel(graphics, label(verticalPage ? "grade" : "angle"), 65, GuiTheme.TEXT);
        drawLabel(graphics, label(verticalPage ? "vertical_length" : "length"), 102, GuiTheme.TEXT);
        boolean auto = verticalPage ? verticalAutomatic : automatic;
        drawLabel(graphics, label(auto ? "mode_auto" : "mode_curve"), 140, GuiTheme.MUTED);
        int y = top + 155;
        for (var line : font.split(message(), panelWidth - 20)) {
            if (y + font.lineHeight > top + panelHeight - 80) break;
            graphics.drawString(font, line, left + 10, y,
                    !horizontalValid || !verticalValid || (status != null && !pending) ? GuiTheme.ERROR : GuiTheme.MUTED, false);
            y += font.lineHeight;
        }
    }

    private void drawLabel(GuiGraphics graphics, Component label, int y, int color) {
        graphics.drawString(font, font.plainSubstrByWidth(label.getString(), panelWidth - 20), left + 10, top + y, color, false);
    }

    private Component message() {
        if (status != null) return status;
        if (!horizontalValid || !verticalValid) return Component.translatable(Feedback.INVALID_PARAMETERS.translationKey());
        Feedback feedback = open.turnout() ? ClientTurnoutConstruction.INSTANCE.previewFeedback()
                : ClientTrackConstruction.INSTANCE.previewFeedback();
        if (feedback != null && feedback != Feedback.START && feedback != Feedback.READY) {
            if (open.turnout() && !horizontalEdited) {
                var detail = ClientTurnoutConstruction.INSTANCE.failureDetail();
                if (detail != null) return detail;
            }
            return Component.translatable(feedback.translationKey());
        }
        if (!verticalPage && horizontalLocked) return label("outward_hint");
        if (open.turnout() && !automatic) return label("turnout_handle_hint");
        if (open.turnout() && automatic) return label("turnout_automatic_hint");
        if (verticalPage && open.verticalLocked()) return label(ClientTrackConstruction.INSTANCE.flatPort(open.start())
                ? "flat_port_hint" : "locked_grade_hint");
        if (verticalPage && verticalAutomatic) return label("automatic_vertical_hint");
        if (!open.turnout() && !verticalPage && automatic) return label("automatic_horizontal_hint");
        return label(verticalPage ? "vertical_hint" : "hint");
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        if (mouseX >= left && mouseX < left + panelWidth && mouseY >= top + 140
                && mouseY < top + panelHeight - 78) graphics.renderTooltip(font, message(), mouseX, mouseY);
    }

    private void restorePreview() {
        if (open.turnout()) ClientTurnoutConstruction.INSTANCE.restorePreview();
        else ClientTrackConstruction.INSTANCE.restorePreview();
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override
    public void removed() {
        restorePreview();
        super.removed();
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.client.model.LoadedModel;
import com.unrealtrainmod.client.model.VehicleScriptModel;
import java.util.List;

/** Legacy {@code VehiclePartsRenderer} for the current vehicle slot. */
public final class VehicleScriptRenderer extends RtmPartsRenderer {
    public int currentMatId;

    private final VehicleScriptModel.ModelObject modelObject;
    private final String modelName;
    private ScriptDrawContext context;
    private final ScriptPartResolver parts;

    VehicleScriptRenderer(LoadedModel.Source source, String modelName, String modelLabel) {
        this.modelObject = source.scriptModel().object();
        this.modelName = modelName;
        parts = new ScriptPartResolver(source, modelLabel);
    }

    public VehicleScriptModel.ModelObject getModelObject() { return modelObject; }
    public String getModelName() { return modelName; }
    public String[] getAllObjNames() { return modelObject.getAllObjNames(); }

    public static final class ModelSet {
        public final VehicleScriptModel.ModelObject modelObj;
        private final Config config;

        ModelSet(Config config, VehicleScriptModel.ModelObject modelObj) {
            this.config = config;
            this.modelObj = modelObj;
        }

        public Config getConfig() { return config; }
    }

    public static final class Config {
        public final String trainName;
        public final boolean smoothing, doCulling;

        Config(String trainName, boolean smoothing, boolean doCulling) {
            this.trainName = trainName;
            this.smoothing = smoothing;
            this.doCulling = doCulling;
        }

        public String getName() { return trainName; }
    }

    void context(ScriptDrawContext value) { context = value; }

    ScriptPartResolver parts() { return parts; }

    @Override
    void release() {
        context = null;
        parts.clear();
        super.release();
    }

    @Override
    protected void registered(Parts group) { group.names().forEach(parts::selection); }

    @Override
    protected void draw(List<String> names) {
        if (context == null) throw new IllegalStateException("Parts.render outside a vehicle script render");
        context.draw(names);
    }

    public float getWheelRotationR(Object entity) {
        return entity instanceof RtmVehicleView view ? view.wheelRotation() : 0;
    }

    public int getTick(Object entity) { return entity instanceof RtmVehicleView view ? view.tick() : 0; }

    public void rotate(float angle, char axis, float x, float y, float z) {
        if (context == null) throw new IllegalStateException("renderer.rotate outside a vehicle script render");
        context.translate(x, y, z);
        switch (axis) {
            case 'X' -> context.rotate(angle, 1, 0, 0);
            case 'Y' -> context.rotate(angle, 0, 1, 0);
            case 'Z' -> context.rotate(angle, 0, 0, 1);
            default -> { }
        }
        context.translate(-x, -y, -z);
    }

    public float getWheelRotationL(Object entity) { return getWheelRotationR(entity); }

    /** Raw RTM progress in {@code 0.0..1.0}; the configuration renderer applies its own easing. */
    public float getDoorMovementR(Object entity) {
        return entity instanceof RtmVehicleView view ? view.doorRight() : 0;
    }

    public float getDoorMovementL(Object entity) {
        return entity instanceof RtmVehicleView view ? view.doorLeft() : 0;
    }

    public float getPantographMovementFront(Object entity) {
        return entity instanceof RtmVehicleView view ? view.pantographMovement() : 0;
    }

    public float getPantographMovementBack(Object entity) { return getPantographMovementFront(entity); }
}

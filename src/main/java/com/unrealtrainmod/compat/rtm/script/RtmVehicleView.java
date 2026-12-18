/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.compat.rtm.RtmPantograph;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.State9Mode;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.State10Mode;
import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleOptions;
import com.unrealtrainmod.vehicle.VehiclePose;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import org.joml.Vector3f;

/** Per-runtime vehicle snapshot. Never retains a native entity or its world. */
public final class RtmVehicleView {
    private static final RenderWorld CLIENT_WORLD = new RenderWorld();

    public final RenderWorld field_70170_p = CLIENT_WORLD;
    public final int seatRotation = 0;
    public int pantograph_B = RtmPantograph.STEPS;
    private float pantographMovement;

    private final Bogie front = new Bogie(false), rear = new Bogie(true);
    private VehiclePose pose;
    private final VehicleOptions options;
    private final ResourceState resourceState = new ResourceState();
    private final Formation formation = new Formation(this);
    private int entityId, tick, light;
    private float speed, wheelRotation, doorLeft, doorRight;
    private int notch, reverser, doorState;
    private byte lightMode, pantograph, destination, announcement;
    private byte interiorLight;

    RtmVehicleView(VehicleOptions options) { this.options = options; }

    void update(int entityId, int tick, int light, float speed, int notch, int reverser, int doorState, int lightMode,
                boolean pantographTargetRaised, int rollsignIndex, int announcementIndex,
                float wheelRotation, float doorLeft, float doorRight, int formationIndex, int formationSize) {
        this.entityId = entityId;
        this.tick = tick;
        this.light = light;
        this.speed = speed;
        this.notch = notch;
        this.reverser = reverser;
        this.doorState = doorState;
        this.lightMode = (byte)lightMode;
        this.pantograph = (byte)(pantographTargetRaised ? 1 : 0);
        this.destination = (byte)Math.clamp(rollsignIndex, 0, Byte.MAX_VALUE);
        this.announcement = (byte)Math.clamp(announcementIndex, 0, Byte.MAX_VALUE);
        this.wheelRotation = wheelRotation;
        this.doorLeft = doorLeft;
        this.doorRight = doorRight;
        formation.update(formationIndex, formationSize);
    }

    void setPose(VehiclePose pose) { this.pose = pose; }

    // RTM applies +yaw around Y and -pitch around X. Expose the exact frame used for this draw.
    public float getField_70177_z() { return pose == null ? 0 : -pose.body().yaw(); }
    public float getField_70125_A() { return pose == null ? 0 : -pose.body().pitch(); }

    public Bogie getBogie(int index) {
        return index == 0 ? front : index == 1 ? rear : null;
    }

    /** Read-only views. The native rear frame points forward, while RTM turns the rear entity around. */
    public final class Bogie {
        private final boolean reversed;
        private VehiclePose sampled;
        private float yaw, pitch;

        private Bogie(boolean reversed) {
            this.reversed = reversed;
            yaw = reversed ? 180 : 0;
        }

        private void sample() {
            if (sampled == pose) return;
            sampled = pose;
            if (pose == null) {
                yaw = reversed ? 180 : 0;
                pitch = 0;
                return;
            }
            var body = pose.body();
            var relative = reversed ? pose.rearBogie() : pose.frontBogie();
            var world = body.rotation().mul(relative.qx(), relative.qy(), relative.qz(), relative.qw());
            var forward = world.transformPositiveZ(new Vector3f());
            float heading = (float)Math.toDegrees(Math.atan2(forward.x, forward.z));
            float slope = (float)Math.toDegrees(Math.atan2(forward.y, Math.hypot(forward.x, forward.z)));
            // Keep both headings close to the body across the +/-180 seam before scripts subtract them.
            yaw = -body.yaw() + Mth.wrapDegrees(heading + body.yaw()) + (reversed ? 180 : 0);
            pitch = reversed ? -slope : slope;
        }

        public float getField_70177_z() { sample(); return yaw; }
        public float getField_70125_A() { sample(); return pitch; }
    }

    int tick() { return tick; }
    float wheelRotation() { return wheelRotation; }
    float doorLeft() { return doorLeft; }
    float doorRight() { return doorRight; }

    float pantographMovement() { return pantographMovement; }
    void setPantographMovement(float progress) {
        pantographMovement = progress;
        pantograph_B = RtmPantograph.STEPS - Math.round(progress * RtmPantograph.STEPS);
    }

    void setCaptureLightMode(int mode) { lightMode = (byte)mode; }

    void setControls(int interiorLight, CompoundTag values) {
        this.interiorLight = (byte)interiorLight;
        resourceState.data.vehicleControls = values;
    }

    /** Signed blocks/tick relative to the owning vehicle's front; multiply by 72 for km/h. */
    public float getSpeed() { return speed; }

    public int getNotch() { return notch; }

    /** Legacy two-way selector: 0 = front (also native neutral), 1 = back. */
    public int getTrainDirection() { return reverser < 0 ? 1 : 0; }

    public byte getTrainStateData(int id) {
        var type = RtmTrainState.getStateType(id);
        if (type == RtmTrainState.TrainStateType.Role && options.state10() == State10Mode.REVERSER) return (byte)(1 - reverser);
        return readState(type);
    }

    public byte getVehicleState(RtmTrainState.TrainStateType type) {
        if (type == RtmTrainState.TrainStateType.Announcement && options.state9() == State9Mode.FAN_RUNNING) return 1;
        return readState(type);
    }

    private byte readState(RtmTrainState.TrainStateType type) {
        return switch (type) {
            case State_TrainDir -> (byte)getTrainDirection();
            case State_Notch -> (byte)notch;
            case State_Door -> (byte)doorState;
            case Light -> lightMode;
            case Pantograph -> pantograph;
            case ChunkLoader -> 0;
            case Destination -> destination;
            case Announcement -> announcement;
            case Role -> formation.role();
            case InteriorLight -> interiorLight;
        };
    }

    public Formation getFormation() { return formation.size() == 0 ? null : formation; }
    public ResourceState getResourceState() { return resourceState; }

    /** Legacy entity ID and JavaBean property for the obfuscated entity tick. */
    public int func_145782_y() { return entityId; }
    public int getField_70173_aa() { return tick; }

    /** Obfuscated 1.12.2 packed-light query used by legacy interior-light scripts. */
    public int func_70070_b() { return light; }

    public static final class RenderWorld {
        public final boolean field_72995_K = true;
    }

    public static final class ResourceState {
        private final DataMap data = new DataMap();

        public DataMap getDataMap() { return data; }
    }

    /** Script-local values cannot override synchronized control indices. */
    public static final class DataMap {
        private final CompoundTag values = new CompoundTag();
        private CompoundTag vehicleControls = new CompoundTag();

        public int getInt(String key) { return button(key) ? vehicleControls.getInt(key) : values.getInt(key); }
        public boolean getBoolean(String key) { return values.getBoolean(key); }
        public void setBoolean(String key, boolean value, int syncMode) { values.putBoolean(key, value); }
        public void setInt(String key, int value, int syncMode) {
            if (!button(key)) values.putInt(key, value);
        }

        private static boolean button(String key) {
            if (!key.startsWith("Button") || key.length() == 6) return false;
            for (int i = 6; i < key.length(); i++) if (!Character.isDigit(key.charAt(i))) return false;
            return true;
        }
    }

    /** Entries describe server-known membership even when a neighbor has no client entity. */
    public static final class Formation {
        private final RtmVehicleView owner;
        private final Map<Integer, FormationEntry> entries = new HashMap<>();
        private int index, size;

        private Formation(RtmVehicleView owner) { this.owner = owner; }

        private void update(int index, int size) {
            this.index = index;
            if (this.size != size) entries.clear();
            this.size = size;
        }

        private byte role() {
            // TrainConsist indexes from the reference rear toward the front. RTM defaults a missing role to 0.
            if (size <= 1 || index == size - 1) return 0;
            return (byte)(index == 0 ? 2 : 1);
        }

        public int size() { return size; }
        public FormationEntry get(int index) {
            return index < 0 || index >= size ? null : entries.computeIfAbsent(index, FormationEntry::new);
        }
        public FormationEntry getEntry(RtmVehicleView entity) { return entity == owner ? get(index) : null; }
    }

    public static final class FormationEntry {
        public final int entryId;
        public final boolean train = true;

        private FormationEntry(int entryId) { this.entryId = entryId; }
    }
}

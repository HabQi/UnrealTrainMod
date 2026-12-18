/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.compat.rtm.RtmScriptProfiles.VehicleOptions;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.vehicle.VehiclePartRole;
import java.io.IOException;
import javax.script.ScriptException;

/** One client-side RTM sound updater per vehicle. */
public final class RtmSoundScriptRuntime implements AutoCloseable {
    private final RtmScriptInstance instance;
    private final RtmScriptProgram program;
    private final Input input;

    @FunctionalInterface
    public interface SoundOutput { void set(String id, double volume, double pitch, boolean looping); }

    public static RtmSoundScriptRuntime request(RtmScriptCache cache, PackageAsset asset, SoundOutput output) throws IOException {
        if (!cache.isReady(asset) && !cache.isFailed(asset)) {
            cache.request(asset);
            return null;
        }
        return new RtmSoundScriptRuntime(cache.program(asset), output);
    }

    private RtmSoundScriptRuntime(RtmScriptProgram program, SoundOutput output) throws IOException {
        this.program = program;
        input = new Input(output);
        instance = new RtmScriptInstance(program);
        boolean ready = false;
        try {
            instance.eval();
            if (!instance.hasFunction("onUpdate")) throw new IOException("Missing RTM sound onUpdate(su)");
            ready = true;
        } finally {
            if (!ready) close();
        }
    }

    public void tick(TrainEntity entity) throws IOException {
        input.entity = input.adapter.sample(entity, entity.renderPose(1), 1, 0, 0);
        input.speed = (float)(Math.abs(entity.runtimeState().speed()) * 3.6);
        try { instance.invoke("onUpdate", input); }
        catch (ScriptException | NoSuchMethodException | RuntimeException | LinkageError exception) {
            throw program.failure("sound update", exception);
        }
    }

    @Override public void close() { instance.close(); }

    public static final class Input {
        private final SoundOutput output;
        private final RtmVehicleAdapter adapter = new RtmVehicleAdapter(VehiclePartRole.BODY, VehicleOptions.DEFAULT);
        private RtmVehicleView entity;
        private float speed;

        private Input(SoundOutput output) { this.output = output; }

        public float getSpeed() { return speed; }
        public int getNotch() { return entity.getNotch(); }
        public RtmVehicleView getEntity() { return entity; }
        public boolean isComplessorActive() { return false; }
        public void playSound(String namespace, String id, double volume, double pitch) {
            playSound(namespace, id, volume, pitch, true);
        }
        public void playSound(String namespace, String id, double volume, double pitch, boolean looping) {
            output.set(namespace + ':' + id, volume, pitch, looping);
        }
        public void stopSound(String namespace, String id) { output.set(namespace + ':' + id, 0, 1, false); }
    }
}

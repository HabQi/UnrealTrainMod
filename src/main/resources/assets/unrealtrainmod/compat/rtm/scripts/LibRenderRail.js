/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
// WTRE fallback using UTM's reusable rigid parts.
// The travel samples are spaced uniformly in |x|/(1 + |x|), including the limiting value at 1.
var utmTurnoutTravelSamples = [
    0.2500000, 0.2916025, 0.3341428, 0.3772273, 0.4204222, 0.4632737, 0.5053308, 0.5461688,
    0.5854102, 0.6227412, 0.6579216, 0.6907883, 0.7212528, 0.7492937, 0.7749464, 0.7982915,
    0.8194425, 0.8385355, 0.8557195, 0.8711488, 0.8849774, 0.8973545, 0.9084217, 0.9183113,
    0.9271454, 0.9350354, 0.9420825, 0.9483776, 0.9540023, 0.9590297, 0.9635248, 0.9675454,
    0.9711430, 0.9743630, 0.9772460, 0.9798278, 0.9821403, 0.9842117, 0.9860672, 0.9877289,
    0.9892167, 0.9905482, 0.9917392, 0.9928037, 0.9937541, 0.9946016, 0.9953562, 0.9960268,
    0.9966216, 0.9971477, 0.9976115, 0.9980188, 0.9983751, 0.9986848, 0.9989524, 0.9991816,
    0.9993760, 0.9995387, 0.9996726, 0.9997802, 0.9998640, 0.9999260, 0.9999681, 0.9999923,
    1.0000000
];

function sigmoid2(x) {
    var magnitude = Math.abs(x);
    var intervals = utmTurnoutTravelSamples.length - 1;
    var sample = intervals * (magnitude / (1 + magnitude));
    var index = Math.min(Math.floor(sample), intervals - 1);
    var start = utmTurnoutTravelSamples[index];
    var value = start + (utmTurnoutTravelSamples[index + 1] - start) * (sample - index);
    return x < 0 ? 0.5 - value : value;
}

function renderRailDynamic2(tileEntity, x, y, z) {
    var junction = tileEntity.getSwitch();
    if (junction === null) return;
    var anchor = tileEntity.getRailPositions()[0];
    GL11.glPushMatrix();
    try {
        GL11.glTranslatef(x + anchor.posX - anchor.blockX, y, z + anchor.posZ - anchor.blockZ);
        var ends = junction.getPoints();
        for (var endpoint = 0; endpoint < ends.length; endpoint++) renderPoint(tileEntity, ends[endpoint]);
    } finally {
        GL11.glPopMatrix();
    }
}

function renderPoint(tileEntity, point) {
    var track = point.rmMain;
    var divisions = Math.max(1, Math.floor(track.getLength() * 2));
    var boundary = Math.floor(divisions / 2);
    if (point.branchDir == RailDir.NONE) {
        renderer.renderRailMapStatic(tileEntity, track, divisions,
                point.mainDirIsPositive ? 0 : boundary + 1,
                point.mainDirIsPositive ? boundary : divisions, leftParts, rightParts);
        return;
    }
    var tip = Math.floor(divisions * TONG_POS);
    var position = point.getMovement();
    for (var route = 0; route < 2; route++) {
        var main = route === 0;
        var map = main ? track : point.rmBranch;
        var side = main ? point.branchDir : point.branchDir.invert();
        var fromStart = main ? point.mainDirIsPositive : point.branchDirIsPositive;
        var travel = main ? position : 1 - position;
        renderRailMapDynamic(tileEntity, map, side, fromStart, TONG_MOVE * travel, tip);
    }
}

function renderRailMapDynamic(tileEntity, railMap, direction, forward, movement, tongueIndex) {
    var length = railMap.getLength();
    var count = Math.max(1, Math.floor(length * 2));
    var middle = Math.floor(count / 2);
    var first = forward ? 0 : middle + 1;
    var last = forward ? middle : count;
    var tip = Math.max(0, Math.min(middle, Math.floor(tongueIndex)));
    var innerLeft = (direction == RailDir.LEFT) === !!forward;
    var fixed = innerLeft ? rightParts : leftParts;
    var moving = innerLeft ? leftParts : rightParts;
    var blade = forward ? (innerLeft ? tongBL : tongBR) : (innerLeft ? tongFL : tongFR);
    var sign = innerLeft ? -1 : 1;
    var scale = renderer.getRailModelScale();
    var pivot = sign * HALF_GAUGE * scale;
    var anchor = tileEntity.getRailPositions()[0];
    var heelResponse = sigmoid2(1);
    var responseSpan = heelResponse - sigmoid2(0);
    var stepsToHeel = Math.max(1, middle);
    for (var sample = first; sample <= last; sample++) {
        if (!railMap.ownsSample(count, sample)) continue;
        var at = railMap.getRailPos(count, sample);
        var fromToe = forward ? sample : count - sample;
        GL11.glPushMatrix();
        try {
            GL11.glTranslatef(at[1] - anchor.posX,
                    railMap.getRailHeight(count, sample) - anchor.posY, at[0] - anchor.posZ);
            GL11.glRotatef(railMap.getRailRotation(count, sample), 0, 1, 0);
            GL11.glRotatef(-railMap.getRailPitch(count, sample), 1, 0, 0);
            fixed.render(renderer);
            if (fromToe < tip) continue;
            // Normalize the easing so the moving rail meets the fixed half without a residual offset.
            var progress = Math.min(1, fromToe / stepsToHeel);
            var taper = (heelResponse - sigmoid2(progress)) / responseSpan;
            var offset = sign * movement * scale * taper;
            GL11.glTranslatef(offset - pivot, 0, 0);
            GL11.glRotatef(-offset * YAW_RATE / length * (forward ? 1 : -1), 0, 1, 0);
            GL11.glTranslatef(pivot, 0, 0);
            (fromToe === tip ? blade : moving).render(renderer);
        } finally {
            GL11.glPopMatrix();
        }
    }
}

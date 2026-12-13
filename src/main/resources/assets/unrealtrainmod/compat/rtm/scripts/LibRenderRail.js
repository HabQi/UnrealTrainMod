/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
// RTM entry point for scripts that register their parts in the script global scope.
function renderRailDynamic2(tileEntity, x, y, z) {
    renderTurnout(tileEntity, x, y, z, {
        left:  { rail: leftParts,  startBlade: tongBL, endBlade: tongFL },
        right: { rail: rightParts, startBlade: tongBR, endBlade: tongFR },
        tipFraction: TONG_POS, travel: TONG_MOVE, halfGauge: HALF_GAUGE, yawRate: YAW_RATE
    });
}

// Parts are registered by the caller. Distances are in unscaled model units.
function renderTurnout(tileEntity, x, y, z, model) {
    var junction = tileEntity.getSwitch();
    if (junction === null) return;
    if (!(model.tipFraction >= 0 && model.tipFraction < 0.5)
            || !(model.travel >= 0 && isFinite(model.travel))
            || !(model.halfGauge > 0 && isFinite(model.halfGauge))
            || (model.yawRate !== undefined && !isFinite(model.yawRate))) {
        throw new Error("Invalid turnout proportions or movement");
    }
    var anchor = tileEntity.getRailPositions()[0];
    var scale = renderer.getRailModelScale();

    function drawRoute(map, direction, forward, movement) {
        var count = map.getSplitCount();
        var middle = Math.floor(count / 2);
        // The start owns the middle sample. The other end resumes at the next one.
        var first = forward ? 0 : middle + 1;
        var last = forward ? middle : count;
        if (direction == RailDir.NONE) {
            renderer.renderRailMapStatic(tileEntity, map, count, first, last, model.left.rail, model.right.rail);
            return;
        }

        var innerLeft = (direction == RailDir.LEFT) === !!forward;
        var fixed = innerLeft ? model.right.rail : model.left.rail;
        var moving = innerLeft ? model.left : model.right;
        var blade = (forward ? moving.startBlade : moving.endBlade) || moving.rail;
        var sign = innerLeft ? -1 : 1;
        var pivot = sign * model.halfGauge * scale;
        var travel = sign * movement * model.travel * scale;
        var span = last - first;
        var tip = Math.min(span, Math.floor(count * model.tipFraction));
        var length = map.getLength();
        var slope = span > 0 ? -4 * travel * count / (span * length) : 0;
        var yawPerOffset = model.yawRate === undefined || span === 0 ? null : -model.yawRate / length;

        for (var sample = first; sample <= last; sample++) {
            var at = map.getRailPos(count, sample);
            var distance = forward ? sample : count - sample;
            GL11.glPushMatrix();
            try {
                GL11.glTranslatef(at[1] - anchor.posX,
                        map.getRailHeight(count, sample) - anchor.posY, at[0] - anchor.posZ);
                GL11.glRotatef(map.getRailRotation(count, sample), 0, 1, 0);
                GL11.glRotatef(-map.getRailPitch(count, sample), 1, 0, 0);
                fixed.render(renderer);
                if (distance < tip) continue;

                // A quartic taper reaches the fixed rail with zero offset and zero slope.
                var remaining = span > 0 ? 1 - distance / span : 1;
                var squared = remaining * remaining;
                var offset = travel * squared * squared;
                var yaw = yawPerOffset === null
                        ? Math.atan(slope * squared * remaining) * 180 / Math.PI
                        : offset * yawPerOffset;
                GL11.glTranslatef(offset - pivot, 0, 0);
                GL11.glRotatef(forward ? yaw : -yaw, 0, 1, 0);
                GL11.glTranslatef(pivot, 0, 0);
                (distance === tip ? blade : moving.rail).render(renderer);
            } finally {
                GL11.glPopMatrix();
            }
        }
    }

    GL11.glPushMatrix();
    try {
        GL11.glTranslatef(x + anchor.posX - anchor.blockX, y, z + anchor.posZ - anchor.blockZ);
        var points = junction.getPoints();
        for (var i = 0; i < points.length; i++) {
            var point = points[i];
            var movement = point.getMovement();
            drawRoute(point.rmMain, point.branchDir, point.mainDirIsPositive, movement);
            if (point.branchDir != RailDir.NONE) {
                drawRoute(point.rmBranch, point.branchDir.invert(), point.branchDirIsPositive, 1 - movement);
            }
        }
    } finally {
        GL11.glPopMatrix();
    }
}

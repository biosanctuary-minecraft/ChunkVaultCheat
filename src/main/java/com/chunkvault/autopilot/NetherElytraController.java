package com.chunkvault.autopilot;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Exact Minecraft 26.2 physics-predictive controller (MPC) for Nether Elytra flight.
 * Simulates trajectories forward using vanilla fall-flying kinematics and firework boost,
 * with smoothed eased rotations, line-of-sight lookahead clamping, vertical floor/ceiling cushion,
 * and 2-stage cave/wall evasion.
 */
public final class NetherElytraController {

    private static final double GRAVITY = 0.08;
    private static final double DRAG_XZ = 0.99;
    private static final double DRAG_Y = 0.98;
    private static final double MIN_SAFE_Y = 33.0;
    private static final double MAX_SAFE_Y = 121.0;

    private NetherElytraController() {}

    @FunctionalInterface
    public interface BlockHazardProbe {
        boolean isHazardous(int bx, int by, int bz);
    }

    public static final class EvadeMemory {
        public float lockedYaw;
        public float lockedPitch;
        public int evadeLockTicks;
        public boolean hasLockedBefore;
        public float lastTurnSign;

        public void reset() {
            lockedYaw = 0.0f;
            lockedPitch = 0.0f;
            evadeLockTicks = 0;
            hasLockedBefore = false;
            lastTurnSign = 0.0f;
        }
    }

    public record SimResult(int safeTicks, Vec3 endPos, Vec3 endVel, boolean crashed) {}

    public record ControlOutput(float nextYaw, float nextPitch, boolean fireRocket,
                                boolean avoiding, boolean requestReplan) {}

    public static Vec3 dirFromYawPitch(float yawDeg, float pitchDeg) {
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        return new Vec3(-Math.sin(yawRad) * cosPitch, -Math.sin(pitchRad), Math.cos(yawRad) * cosPitch);
    }

    public static float stepYaw(float curYaw, float targetYaw, float maxStep) {
        float diff = Mth.wrapDegrees(targetYaw - curYaw);
        return Mth.wrapDegrees(curYaw + Mth.clamp(diff, -maxStep, maxStep));
    }

    public static float stepPitch(float curPitch, float targetPitch, float maxStep) {
        float diff = targetPitch - curPitch;
        return Mth.clamp(curPitch + Mth.clamp(diff, -maxStep, maxStep), -85.0f, 85.0f);
    }

    public static float easeYaw(float curYaw, float targetYaw, float gain, float maxStep) {
        float diff = Mth.wrapDegrees(targetYaw - curYaw);
        float abs = Math.abs(diff);
        if (abs <= 0.25f) {
            return Mth.wrapDegrees(targetYaw);
        }
        float step = abs * gain;
        if (step < 0.35f) {
            step = Math.min(abs, 0.35f);
        }
        step = Math.min(step, maxStep);
        return Mth.wrapDegrees(curYaw + Math.copySign(step, diff));
    }

    public static float easePitch(float curPitch, float targetPitch, float gain, float maxStep) {
        float clampedTarget = Mth.clamp(targetPitch, -85.0f, 85.0f);
        float diff = clampedTarget - curPitch;
        float abs = Math.abs(diff);
        if (abs <= 0.25f) {
            return clampedTarget;
        }
        float step = abs * gain;
        if (step < 0.35f) {
            step = Math.min(abs, 0.35f);
        }
        step = Math.min(step, maxStep);
        return Mth.clamp(curPitch + Math.copySign(step, diff), -85.0f, 85.0f);
    }

    /**
     * Exact Minecraft 26.2 LivingEntity.updateFallFlyingMovement + FireworkRocketEntity velocity step.
     */
    public static Vec3 stepElytraPhysics(Vec3 vel, float yawDeg, float pitchDeg, boolean rocketActive) {
        Vec3 look = dirFromYawPitch(yawDeg, pitchDeg);
        double vx = vel.x;
        double vy = vel.y;
        double vz = vel.z;

        if (rocketActive) {
            vx += look.x * 0.1 + (look.x * 1.5 - vx) * 0.5;
            vy += look.y * 0.1 + (look.y * 1.5 - vy) * 0.5;
            vz += look.z * 0.1 + (look.z * 1.5 - vz) * 0.5;
        }

        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        double cosSq = cosPitch * cosPitch;
        double lookHoriz = Math.hypot(look.x, look.z);
        double horizVel = Math.hypot(vx, vz);

        vy += GRAVITY * (-1.0 + cosSq * 0.75);

        if (vy < 0.0 && lookHoriz > 1e-6) {
            double lift = vy * -0.1 * cosSq;
            vx += look.x * lift / lookHoriz;
            vy += lift;
            vz += look.z * lift / lookHoriz;
        }

        if (pitchRad < 0.0 && lookHoriz > 1e-6) {
            double pitchLift = horizVel * -Math.sin(pitchRad) * 0.04;
            vx -= look.x * pitchLift / lookHoriz;
            vy += pitchLift * 3.2;
            vz -= look.z * pitchLift / lookHoriz;
        }

        if (lookHoriz > 1e-6) {
            vx += (look.x / lookHoriz * horizVel - vx) * 0.1;
            vz += (look.z / lookHoriz * horizVel - vz) * 0.1;
        }

        return new Vec3(vx * DRAG_XZ, vy * DRAG_Y, vz * DRAG_XZ);
    }

    /**
     * Forward-simulates player motion for {@code ticks} ticks with inflated collision margin.
     */
    public static SimResult simulateTrajectory(BlockHazardProbe probe,
                                               Vec3 startPos, Vec3 startVel,
                                               float startYaw, float startPitch,
                                               float targetYaw, float targetPitch,
                                               float yawRate, float pitchRate,
                                               int ticks, int rocketTicks, double margin) {
        return simulateTrajectoryInternal(probe, startPos, startVel, startYaw, startPitch,
                targetYaw, targetPitch, 1.0f, yawRate, 1.0f, pitchRate, false, ticks, rocketTicks, margin);
    }

    /**
     * Forward-simulates player motion using eased yaw/pitch gains matching actual controller actuation.
     */
    public static SimResult simulateTrajectoryEased(BlockHazardProbe probe,
                                                    Vec3 startPos, Vec3 startVel,
                                                    float startYaw, float startPitch,
                                                    float targetYaw, float targetPitch,
                                                    float yawGain, float yawRate,
                                                    float pitchGain, float pitchRate,
                                                    int ticks, int rocketTicks, double margin) {
        return simulateTrajectoryInternal(probe, startPos, startVel, startYaw, startPitch,
                targetYaw, targetPitch, yawGain, yawRate, pitchGain, pitchRate, true, ticks, rocketTicks, margin);
    }

    private static SimResult simulateTrajectoryInternal(BlockHazardProbe probe,
                                                      Vec3 startPos, Vec3 startVel,
                                                      float startYaw, float startPitch,
                                                      float targetYaw, float targetPitch,
                                                      float yawGain, float yawRate,
                                                      float pitchGain, float pitchRate,
                                                      boolean eased,
                                                      int ticks, int rocketTicks, double margin) {
        Vec3 pos = startPos;
        Vec3 vel = startVel;
        float yaw = startYaw;
        float pitch = startPitch;

        for (int t = 0; t < ticks; t++) {
            if (eased) {
                yaw = easeYaw(yaw, targetYaw, yawGain, yawRate);
                pitch = easePitch(pitch, targetPitch, pitchGain, pitchRate);
            } else {
                yaw = stepYaw(yaw, targetYaw, yawRate);
                pitch = stepPitch(pitch, targetPitch, pitchRate);
            }
            vel = stepElytraPhysics(vel, yaw, pitch, t < rocketTicks);

            double stepLen = vel.length();
            int substeps = stepLen > 0.8 ? 2 : 1;
            for (int s = 1; s <= substeps; s++) {
                double frac = (double) s / substeps;
                double nx = pos.x + vel.x * frac;
                double ny = pos.y + vel.y * frac;
                double nz = pos.z + vel.z * frac;
                if (ny <= MIN_SAFE_Y || ny >= MAX_SAFE_Y || isBodyBlocked(probe, nx, ny, nz, margin)) {
                    return new SimResult(t, new Vec3(nx, ny, nz), vel, true);
                }
            }
            pos = pos.add(vel);
        }
        return new SimResult(ticks, pos, vel, false);
    }

    /**
     * Simulates rocket burn while actively steering along the planned path so tight cave bends don't veto valid boosts.
     */
    public static SimResult simulatePathRocket(BlockHazardProbe probe,
                                               List<Vec3> path,
                                               Vec3 startPos, Vec3 startVel,
                                               float startYaw, float startPitch,
                                               float fallbackYaw, float fallbackPitch,
                                               int ticks, int rocketTicks, double margin) {
        Vec3 pos = startPos;
        Vec3 vel = startVel;
        float yaw = startYaw;
        float pitch = startPitch;
        boolean followPath = path != null && path.size() >= 2;

        for (int t = 0; t < ticks; t++) {
            float targetYaw = fallbackYaw;
            float targetPitch = fallbackPitch;
            if (followPath) {
                Vec3 aimPt = computeSafePursuitPoint(probe, path, pos, 9.0);
                double dx = aimPt.x - pos.x;
                double dy = aimPt.y - (pos.y + 0.6);
                double dz = aimPt.z - pos.z;
                double h = Math.max(0.5, Math.hypot(dx, dz));
                targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                float geomPitch = (float) Math.toDegrees(-Math.atan2(dy, h));
                double floorDist = measureVerticalClearance(probe, pos, vel, -1, 3.0);
                double ceilDist = measureVerticalClearance(probe, pos, vel, 1, 3.0);
                if (floorDist < 2.2 || ceilDist < 2.2) {
                    geomPitch += (float) Mth.clamp((floorDist - ceilDist) * 6.5, -14.0, 14.0);
                }
                targetPitch = Mth.clamp(geomPitch, -24.0f, 22.0f);
            }
            yaw = easeYaw(yaw, targetYaw, 0.42f, 13.0f);
            pitch = easePitch(pitch, targetPitch, 0.55f, 8.0f);
            vel = stepElytraPhysics(vel, yaw, pitch, t < rocketTicks);

            double stepLen = vel.length();
            int substeps = stepLen > 0.8 ? 2 : 1;
            for (int s = 1; s <= substeps; s++) {
                double frac = (double) s / substeps;
                double nx = pos.x + vel.x * frac;
                double ny = pos.y + vel.y * frac;
                double nz = pos.z + vel.z * frac;
                if (ny <= MIN_SAFE_Y || ny >= MAX_SAFE_Y || isBodyBlocked(probe, nx, ny, nz, margin)) {
                    return new SimResult(t, new Vec3(nx, ny, nz), vel, true);
                }
            }
            pos = pos.add(vel);
        }
        return new SimResult(ticks, pos, vel, false);
    }

    public static boolean isBodyBlocked(BlockHazardProbe probe, double px, double py, double pz, double margin) {
        if (py <= MIN_SAFE_Y || py >= MAX_SAFE_Y) {
            return true;
        }
        double[] lat = margin <= 0.35 ? new double[]{0.0} : new double[]{0.0, -margin, margin};
        double[] verts;
        if (margin >= 0.8) {
            verts = new double[]{-0.85, 0.0, 0.75, 1.35};
        } else if (margin >= 0.50) {
            verts = new double[]{-0.45, 0.35, 1.15};
        } else if (margin > 0.35) {
            verts = new double[]{-0.25, 0.45, 1.20};
        } else {
            verts = new double[]{-0.15, 0.55, 1.25};
        }
        for (double ox : lat) {
            for (double oz : lat) {
                int bx = Mth.floor(px + ox);
                int bz = Mth.floor(pz + oz);
                for (double oy : verts) {
                    int by = Mth.floor(py + oy);
                    if (probe.isHazardous(bx, by, bz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int measureLocalClearance(BlockHazardProbe probe, Vec3 pos) {
        int bx = Mth.floor(pos.x);
        int by = Mth.floor(pos.y + 0.5);
        int bz = Mth.floor(pos.z);
        for (int r = 1; r <= 6; r++) {
            if (probe.isHazardous(bx + r, by, bz)
                    || probe.isHazardous(bx - r, by, bz)
                    || probe.isHazardous(bx, by, bz + r)
                    || probe.isHazardous(bx, by, bz - r)
                    || probe.isHazardous(bx, by + r, bz)
                    || probe.isHazardous(bx, by - r, bz)) {
                return r;
            }
        }
        return 6;
    }

    private static double measureVerticalClearance(BlockHazardProbe probe, Vec3 pos, Vec3 vel, int dirY, double maxDist) {
        double best = maxDist;
        double[] sampleT = {0.0, 5.0};
        for (double t : sampleT) {
            double sx = pos.x + vel.x * t;
            double sy = pos.y + vel.y * t + (dirY > 0 ? 0.6 : 0.0);
            double sz = pos.z + vel.z * t;
            int bx = Mth.floor(sx);
            int bz = Mth.floor(sz);
            for (double d = 0.5; d <= maxDist; d += 0.5) {
                int by = Mth.floor(sy + dirY * d);
                if (by <= MIN_SAFE_Y || by >= MAX_SAFE_Y || probe.isHazardous(bx, by, bz)) {
                    if (d < best) {
                        best = d;
                    }
                    break;
                }
            }
        }
        return best;
    }

    private static boolean hasDirectLineOfSight(BlockHazardProbe probe, Vec3 a, Vec3 b, double margin) {
        double dist = a.distanceTo(b);
        if (dist < 1.0) {
            return true;
        }
        int steps = Math.max(2, (int) Math.ceil(dist / 1.25));
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double x = Mth.lerp(t, a.x, b.x);
            double y = Mth.lerp(t, a.y, b.y);
            double z = Mth.lerp(t, a.z, b.z);
            if (isBodyBlocked(probe, x, y, z, margin)) {
                return false;
            }
        }
        return true;
    }

    private static Vec3 computeSafePursuitPoint(BlockHazardProbe probe, List<Vec3> path,
                                                Vec3 pos, double desiredLookahead) {
        for (double la = desiredLookahead; la >= 5.5; la -= 2.5) {
            Vec3 cand = NetherElytraPathfinder.computePursuitPoint(path, pos, la);
            if (hasDirectLineOfSight(probe, pos, cand, 0.55)) {
                return cand;
            }
        }
        return NetherElytraPathfinder.computePursuitPoint(path, pos, 5.0);
    }

    private static final float TRACK_YAW_GAIN = 0.40f;
    private static final float TRACK_YAW_RATE = 12.0f;
    private static final float TRACK_PITCH_GAIN = 0.55f;
    private static final float TRACK_PITCH_RATE = 8.0f;

    private record Track(float yaw, float pitch, double dyAim, int localClearance, boolean tightCave) {}

    /**
     * Path-tracking target (yaw/pitch) exactly as the normal controller branch steers.
     * Shared by the live controller and the closed-loop rollout so predictions match real behaviour.
     */
    private static Track computeTrack(BlockHazardProbe probe, List<Vec3> path, BlockPos fallbackGoal,
                                      Vec3 pos, Vec3 vel, boolean rocketActive) {
        double speedBps = vel.length() * 20.0;
        int localClearance = measureLocalClearance(probe, pos);
        boolean tightCave = localClearance <= 3;

        double desiredLookahead;
        if (tightCave) {
            desiredLookahead = Mth.clamp(speedBps * 0.60, 7.0, 12.0);
        } else if (localClearance <= 4) {
            desiredLookahead = Mth.clamp(speedBps * 0.70, 9.0, 16.0);
        } else {
            desiredLookahead = Mth.clamp(speedBps * 0.75, 11.0, 21.0);
        }

        Vec3 aim;
        if (path != null && !path.isEmpty()) {
            aim = computeSafePursuitPoint(probe, path, pos, desiredLookahead);
        } else if (fallbackGoal != null) {
            aim = new Vec3(
                    fallbackGoal.getX() + 0.5,
                    Mth.clamp(fallbackGoal.getY() + 0.5, 44.0, 102.0),
                    fallbackGoal.getZ() + 0.5);
        } else {
            aim = pos.add(vel.scale(10.0));
        }

        double dx = aim.x - pos.x;
        double dyAim = aim.y - (pos.y + 0.6);
        double dz = aim.z - pos.z;
        double horizDist = Math.max(0.5, Math.hypot(dx, dz));
        float idealYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float geomPitch = (float) Math.toDegrees(-Math.atan2(dyAim, horizDist));

        double desiredVy = Mth.clamp(dyAim * 0.035, -0.35, 0.35);
        float glideTrim = rocketActive ? 0.0f : -7.5f;
        float vyDamp = (float) ((vel.y - desiredVy) * 14.0);
        float idealPitch = geomPitch + glideTrim + vyDamp;

        double floorDist = measureVerticalClearance(probe, pos, vel, -1, 3.0);
        double ceilDist = measureVerticalClearance(probe, pos, vel, 1, 3.0);
        if (floorDist < 2.5 || ceilDist < 2.5) {
            double verticalError = floorDist - ceilDist;
            idealPitch += (float) Mth.clamp(verticalError * 6.5, -14.0, 14.0);
        }
        // Low energy without a rocket: never hold a steep nose-up attitude (stalls and sinks into the floor).
        if (!rocketActive && speedBps < 11.0 && floorDist >= 2.0) {
            idealPitch = Math.max(idealPitch, -12.0f);
        }
        idealPitch = Mth.clamp(idealPitch, -28.0f, 24.0f);

        if (pos.y < 36.0) {
            idealPitch = Math.min(idealPitch, -10.0f);
        } else if (pos.y > 117.5) {
            idealPitch = Math.max(idealPitch, 10.0f);
        }
        return new Track(idealYaw, idealPitch, dyAim, localClearance, tightCave);
    }

    /**
     * Closed-loop rollout: re-runs the path tracker every simulated tick (exactly like the live
     * controller), so rocket/turn decisions are validated against the trajectory we will really fly.
     */
    public static SimResult simulateClosedLoop(BlockHazardProbe probe, List<Vec3> path, BlockPos fallbackGoal,
                                               Vec3 startPos, Vec3 startVel,
                                               float startYaw, float startPitch, boolean startRocketActive,
                                               int ticks, int rocketTicks, double margin) {
        Vec3 pos = startPos;
        Vec3 vel = startVel;
        float yaw = startYaw;
        float pitch = startPitch;
        for (int t = 0; t < ticks; t++) {
            boolean trackRocket = t == 0 ? startRocketActive : t < rocketTicks;
            Track tr = computeTrack(probe, path, fallbackGoal, pos, vel, trackRocket);
            yaw = easeYaw(yaw, tr.yaw(), TRACK_YAW_GAIN, TRACK_YAW_RATE);
            pitch = easePitch(pitch, tr.pitch(), TRACK_PITCH_GAIN, TRACK_PITCH_RATE);
            vel = stepElytraPhysics(vel, yaw, pitch, t < rocketTicks);

            double stepLen = vel.length();
            int substeps = stepLen > 0.8 ? 2 : 1;
            for (int s = 1; s <= substeps; s++) {
                double frac = (double) s / substeps;
                double nx = pos.x + vel.x * frac;
                double ny = pos.y + vel.y * frac;
                double nz = pos.z + vel.z * frac;
                if (ny <= MIN_SAFE_Y || ny >= MAX_SAFE_Y || isBodyBlocked(probe, nx, ny, nz, margin)) {
                    return new SimResult(t, new Vec3(nx, ny, nz), vel, true);
                }
            }
            pos = pos.add(vel);
        }
        return new SimResult(ticks, pos, vel, false);
    }

    /**
     * Closed-loop Nether Elytra controller with predictive trajectory checks, safe rocket gating,
     * dynamic speed & lookahead scaling, soft vertical cushioning, and 2-stage smoothed evasion.
     */
    public static ControlOutput computeControl(BlockHazardProbe probe,
                                               List<Vec3> path,
                                               BlockPos fallbackGoal,
                                               Vec3 pos, Vec3 vel,
                                               float curYaw, float curPitch,
                                               boolean rocketActive,
                                               double maxCruiseBps,
                                               EvadeMemory mem) {
        double speedBps = vel.length() * 20.0;
        Track track = computeTrack(probe, path, fallbackGoal, pos, vel, rocketActive);
        int localClearance = track.localClearance();
        boolean tightCave = track.tightCave();

        Vec3 evalAim;
        if (path != null && !path.isEmpty()) {
            double evalLookahead = Mth.clamp(speedBps * 1.3, 18.0, 34.0);
            evalAim = NetherElytraPathfinder.computePursuitPoint(path, pos, evalLookahead);
        } else {
            evalAim = new Vec3(
                    fallbackGoal.getX() + 0.5,
                    Mth.clamp(fallbackGoal.getY() + 0.5, 44.0, 102.0),
                    fallbackGoal.getZ() + 0.5);
        }

        Vec3 fwdVec = vel.lengthSqr() > 0.04 ? vel : dirFromYawPitch(curYaw, curPitch);
        double upcomingTurnDeg = (path == null || path.size() < 2)
                ? 0.0
                : NetherElytraPathfinder.computeUpcomingTurnDeg(path, pos, fwdVec, 38.0);

        double targetSpeed = Mth.clamp(maxCruiseBps, 14.0, 21.0);
        if (localClearance <= 2) {
            targetSpeed = Math.min(targetSpeed, 11.5);
        } else if (localClearance == 3) {
            targetSpeed = Math.min(targetSpeed, 13.0);
        } else if (localClearance == 4) {
            targetSpeed = Math.min(targetSpeed, 15.0);
        }
        if (upcomingTurnDeg > 48.0) {
            targetSpeed = Math.min(targetSpeed, 12.0);
        } else if (upcomingTurnDeg > 22.0) {
            targetSpeed = Math.min(targetSpeed, 14.0);
        }

        float idealYaw = track.yaw();
        float idealPitch = track.pitch();
        double dyAim = track.dyAim();

        int existingRocketTicks = rocketActive ? 14 : 0;
        double cruiseMargin = tightCave ? 0.55 : 0.85;
        SimResult idealSim = simulateClosedLoop(
                probe, path, fallbackGoal, pos, vel, curYaw, curPitch, rocketActive,
                24, existingRocketTicks, cruiseMargin);
        float trackYaw = easeYaw(curYaw, idealYaw, TRACK_YAW_GAIN, TRACK_YAW_RATE);
        float trackPitch = easePitch(curPitch, idealPitch, TRACK_PITCH_GAIN, TRACK_PITCH_RATE);

        if (!idealSim.crashed()) {
            mem.evadeLockTicks = 0;
            mem.lastTurnSign = 0.0f;

            boolean fireRocket = false;
            if (!rocketActive) {
                boolean needBoost = speedBps < targetSpeed - 1.5
                        || (dyAim > 3.5 && speedBps < 16.0)
                        || (vel.y < -0.10 && speedBps < 13.5)
                        || speedBps < 10.0;
                if (needBoost) {
                    double rocketMargin = tightCave ? 0.55 : 0.95;
                    SimResult rocketSim = simulateClosedLoop(
                            probe, path, fallbackGoal, pos, vel, curYaw, curPitch, false,
                            32, 22, rocketMargin);
                    if (!rocketSim.crashed()
                            && rocketSim.endPos().y >= 35.0
                            && rocketSim.endPos().y <= 118.0) {
                        fireRocket = true;
                    }
                }
            }
            return new ControlOutput(trackYaw, trackPitch, fireRocket, false, false);
        }

        // Tracking alone would crash (usually low energy sinking into a floor/slope): a path-following
        // rocket restores speed and lift, so prefer it over a blind evasive manoeuvre.
        if (!rocketActive && speedBps < 14.0) {
            SimResult rescueSim = simulateClosedLoop(
                    probe, path, fallbackGoal, pos, vel, curYaw, curPitch, false,
                    28, 22, Math.min(cruiseMargin, 0.55));
            if (!rescueSim.crashed()
                    && rescueSim.endPos().y >= 35.0
                    && rescueSim.endPos().y <= 118.0) {
                mem.evadeLockTicks = 0;
                mem.lastTurnSign = 0.0f;
                return new ControlOutput(trackYaw, trackPitch, true, false, false);
            }
        }

        // Reactive 2-stage MPC avoidance with eased rotations matched to simulation
        if (mem.evadeLockTicks > 0 && mem.hasLockedBefore) {
            SimResult lockedSim = simulateTrajectoryEased(
                    probe, pos, vel, curYaw, curPitch, mem.lockedYaw, mem.lockedPitch,
                    0.42f, 12.0f, 0.65f, 10.0f, 24, existingRocketTicks, cruiseMargin);
            if (!lockedSim.crashed()) {
                mem.evadeLockTicks--;
                float nextYaw = easeYaw(curYaw, mem.lockedYaw, 0.42f, 12.0f);
                float nextPitch = easePitch(curPitch, mem.lockedPitch, 0.65f, 10.0f);
                boolean rescueRocket = shouldFireRescueRocket(
                        probe, pos, vel, curYaw, curPitch, mem.lockedYaw, mem.lockedPitch, rocketActive, speedBps);
                return new ControlOutput(nextYaw, nextPitch, rescueRocket, true, true);
            }
        }

        // Stage 1: Gentle corridor nudge
        float[] stage1Yaws = {0f, 12f, -12f, 24f, -24f, 38f, -38f};
        float[] stage1Pitches = {-22f, -12f, 0f, 12f, 24f, 40f};
        double stage1BestScore = -Double.MAX_VALUE;
        float stage1Yaw = curYaw;
        float stage1Pitch = curPitch;
        boolean stage1Found = false;

        for (float yo : stage1Yaws) {
            float cy = Mth.wrapDegrees(curYaw + yo);
            for (float cp : stage1Pitches) {
                if (pos.y > 118.0 && cp < 0.0f) continue;
                if (pos.y < 36.0 && cp > 0.0f) continue;

                SimResult sim = simulateTrajectoryEased(
                        probe, pos, vel, curYaw, curPitch, cy, cp,
                        0.40f, 10.0f, 0.65f, 10.0f, 24, existingRocketTicks, cruiseMargin);
                if (sim.crashed()) {
                    continue;
                }
                double score = scoreCandidate(sim, cy, curYaw, evalAim, mem, 0.0f);
                if (score > stage1BestScore) {
                    stage1BestScore = score;
                    stage1Yaw = cy;
                    stage1Pitch = cp;
                    stage1Found = true;
                }
            }
        }

        if (stage1Found) {
            mem.lockedYaw = stage1Yaw;
            mem.lockedPitch = stage1Pitch;
            mem.evadeLockTicks = 6;
            mem.hasLockedBefore = true;
            boolean rescueRocket = shouldFireRescueRocket(
                    probe, pos, vel, curYaw, curPitch, stage1Yaw, stage1Pitch, rocketActive, speedBps);
            float nextYaw = easeYaw(curYaw, stage1Yaw, 0.40f, 10.0f);
            float nextPitch = easePitch(curPitch, stage1Pitch, 0.65f, 10.0f);
            return new ControlOutput(nextYaw, nextPitch, rescueRocket, true, tightCave);
        }

        // Stage 2: Full wall / dead-end escape
        float[] stage2Yaws = {0f, 25f, -25f, 55f, -55f, 90f, -90f, 125f, -125f, 155f, -155f, 180f};
        float[] stage2Pitches = {-26f, -14f, 0f, 14f, 28f, 40f};

        float bestYaw = Mth.wrapDegrees(curYaw + 145.0f);
        float bestPitch = -8.0f;
        int bestSafeTicks = -1;
        boolean usedTightEscape = false;
        float stage2MaxYaw = idealSim.safeTicks() < 8 ? 15.5f : 13.5f;

        for (double evalMargin : new double[]{cruiseMargin, 0.40}) {
            double bestScore = -Double.MAX_VALUE;
            float candBestYaw = bestYaw;
            float candBestPitch = bestPitch;
            int candBestSafe = -1;

            for (float yo : stage2Yaws) {
                float cy = Mth.wrapDegrees(curYaw + yo);
                for (float cp : stage2Pitches) {
                    if (pos.y > 118.0 && cp < 0.0f) continue;
                    if (pos.y < 36.0 && cp > 0.0f) continue;

                    SimResult sim = simulateTrajectoryEased(
                            probe, pos, vel, curYaw, curPitch, cy, cp,
                            0.50f, stage2MaxYaw, 0.65f, 10.0f, 24, existingRocketTicks, evalMargin);

                    double score = scoreCandidate(sim, cy, curYaw, evalAim, mem, yo);
                    if (evalMargin < 0.45 && !sim.crashed()
                            && !isBodyBlocked(probe, sim.endPos().x, sim.endPos().y, sim.endPos().z, cruiseMargin)) {
                        score += 45.0;
                    }

                    if (score > bestScore) {
                        bestScore = score;
                        candBestYaw = cy;
                        candBestPitch = cp;
                        candBestSafe = sim.safeTicks();
                    }
                }
            }

            if (candBestSafe > bestSafeTicks) {
                bestYaw = candBestYaw;
                bestPitch = candBestPitch;
                bestSafeTicks = candBestSafe;
                usedTightEscape = evalMargin < 0.45;
            }
            if (bestSafeTicks > 4) {
                break;
            }
        }

        float deltaBest = Mth.wrapDegrees(bestYaw - curYaw);
        if (Math.abs(deltaBest) >= 40.0f) {
            mem.lastTurnSign = Math.signum(deltaBest);
        }
        mem.lockedYaw = bestYaw;
        mem.lockedPitch = bestPitch;
        mem.evadeLockTicks = usedTightEscape ? 5 : 10;
        mem.hasLockedBefore = true;

        boolean rescueRocket = shouldFireRescueRocket(
                probe, pos, vel, curYaw, curPitch, bestYaw, bestPitch, rocketActive, speedBps);
        float nextYaw = easeYaw(curYaw, bestYaw, 0.50f, stage2MaxYaw);
        float nextPitch = easePitch(curPitch, bestPitch, 0.65f, 10.0f);
        return new ControlOutput(nextYaw, nextPitch, rescueRocket, true, true);
    }

    private static double scoreCandidate(SimResult sim, float cy, float curYaw, Vec3 evalAim,
                                         EvadeMemory mem, float yawOffsetDeg) {
        double score = sim.safeTicks() * 12.0 + (sim.crashed() ? 0.0 : 120.0);
        double endHorizDist = Math.hypot(sim.endPos().x - evalAim.x, sim.endPos().z - evalAim.z);
        double endVertDist = Math.abs(sim.endPos().y - evalAim.y);
        score -= endHorizDist * 0.45 + endVertDist * 0.12;
        score -= Math.abs(Mth.wrapDegrees(cy - curYaw)) * 0.15;
        if (mem.hasLockedBefore && Math.abs(Mth.wrapDegrees(cy - mem.lockedYaw)) < 25.0f) {
            score += 25.0;
        }
        if (Math.abs(yawOffsetDeg) >= 45.0f && mem.lastTurnSign != 0.0f && Math.signum(yawOffsetDeg) == mem.lastTurnSign) {
            score += 45.0;
        }
        if (sim.endPos().y < 36.0) {
            score -= (36.0 - sim.endPos().y) * 15.0;
        } else if (sim.endPos().y > 117.5) {
            score -= (sim.endPos().y - 117.5) * 15.0;
        }
        if (sim.endPos().y > 102.0) {
            score -= (sim.endPos().y - 102.0) * 1.5;
        }
        return score;
    }

    private static boolean shouldFireRescueRocket(BlockHazardProbe probe, Vec3 pos, Vec3 vel,
                                                  float curYaw, float curPitch,
                                                  float targetYaw, float targetPitch,
                                                  boolean rocketActive, double speedBps) {
        if (rocketActive || speedBps >= 8.5) {
            return false;
        }
        SimResult sim = simulateTrajectoryEased(
                probe, pos, vel, curYaw, curPitch, targetYaw, targetPitch,
                0.45f, 14.0f, 0.65f, 10.0f, 24, 20, 0.95);
        return !sim.crashed() && sim.endPos().y >= 35.0 && sim.endPos().y <= 118.0;
    }
}

package com.griefkit.modules;

import com.griefkit.GriefKit;
import com.griefkit.placement.PlacementStep;

import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

public class HighwayClogger extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgRender  = settings.createGroup("Render");

    public enum PatternMode {
        FULL,
        CHECKER
    }

    private final Setting<PatternMode> pattern = sgGeneral.add(new EnumSetting.Builder<PatternMode>()
        .name("pattern")
        .description("Clogging pattern to apply on top of each highway slice.")
        .defaultValue(PatternMode.CHECKER)
        .build()
    );

    private final Setting<Boolean> renderGhosts = sgRender.add(new BoolSetting.Builder()
        .name("render-patterns")
        .description("Render clog pattern previews and scheduled pulses on top of detected highways.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> renderPreviewOutlines = sgRender.add(new BoolSetting.Builder()
        .name("preview-outlines")
        .description("Render red outline-only boxes for possible clog pattern positions near highways.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> previewOutlineColor = sgRender.add(new ColorSetting.Builder()
        .name("preview-outline-color")
        .description("Color of outline-only preview boxes for possible clog placements.")
        .defaultValue(new SettingColor(255, 0, 0, 200))
        .build()
    );

    private final Setting<Boolean> renderScheduledPulse = sgRender.add(new BoolSetting.Builder()
        .name("scheduled-pulse")
        .description("Render filled, pulsing boxes for clog blocks that have been scheduled for placement.")
        .defaultValue(true)
        .build()
    );

    private final Setting<SettingColor> scheduledColor = sgRender.add(new ColorSetting.Builder()
        .name("scheduled-color")
        .description("Base color for pulsing boxes of scheduled clog blocks (green at ~50% opacity).")
        .defaultValue(new SettingColor(0, 255, 0, 128))
        .build()
    );

    private static final int SCAN_RADIUS = 64;
    private static final int SCAN_INTERVAL_TICKS = 5;
    private static final double PLACEMENT_RANGE = 5.13;
    private static final double START_BEHIND_DISTANCE = 1.0;
    private static final double SLICE_TIMEOUT_MS = 3500.0;
    private static final double MAX_GHOST_RENDER_DISTANCE = 12.0;
    private static final double FADE_TIME_MS             = 600.0;
    private static final double PULSE_PERIOD_MS          = 400.0;
    private static final double SCHEDULED_FADE_OUT_MS    = 800.0;

    private PatternMode lastPatternMode = null;

    private static final int[][] DIRS_8 = new int[][] {
        { 1,  0},
        {-1,  0},
        { 0,  1},
        { 0, -1},
        { 1,  1},
        { 1, -1},
        {-1,  1},
        {-1, -1}
    };

    private int scanCooldown = 0;

    @Override
    public void onActivate() {
        super.onActivate();
        lastPatternMode = pattern.get();
        highwayMap.clear();
        clogNodes.clear();
    }

    private static class Highway {
        final BlockPos center;
        final int y;
        final int dirX;
        final int dirZ;
        final int rightX;
        final int rightZ;
        final int wMin;
        final int wMax;
        final int stepSize;

        Highway(BlockPos center, int y, int dirX, int dirZ, int rightX, int rightZ, int wMin, int wMax) {
            this.center = center.toImmutable();
            this.y = y;
            this.dirX = dirX;
            this.dirZ = dirZ;
            this.rightX = rightX;
            this.rightZ = rightZ;
            this.wMin = wMin;
            this.wMax = wMax;
            this.stepSize = Math.abs(dirX) + Math.abs(dirZ);
        }
    }

    private static class HighwayEntry {
        final Highway highway;
        long lastSeenCleanMs;
        Long dirtyUntilMs;

        HighwayEntry(Highway highway, long now) {
            this.highway = highway;
            this.lastSeenCleanMs = now;
            this.dirtyUntilMs = null;
        }

        boolean isAlive(long now) {
            return dirtyUntilMs == null || now <= dirtyUntilMs;
        }
    }

    private static class ClogNode {
        final BlockPos pos;
        long firstSeenMs;
        boolean scheduled;
        long scheduledAtMs;
        boolean placed;
        long placedAtMs;

        ClogNode(BlockPos pos, long firstSeenMs) {
            this.pos = pos.toImmutable();
            this.firstSeenMs = firstSeenMs;
            this.scheduled = false;
            this.scheduledAtMs = 0L;
            this.placed = false;
            this.placedAtMs = 0L;
        }
    }

    private final Map<Long, HighwayEntry> highwayMap = new HashMap<>();
    private final Map<BlockPos, ClogNode> clogNodes = new HashMap<>();

    public HighwayClogger() {
        super(GriefKit.CATEGORY, "highway-clogger", "Clogs detected nether highways behind you using PlacementManager.");
    }

    @Override
    public void onDeactivate() {
        highwayMap.clear();
        clogNodes.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;

        PatternMode current = pattern.get();
        if (lastPatternMode != current) {
            clogNodes.clear();
            highwayMap.clear();
            lastPatternMode = current;
        }

        if (scanCooldown <= 0) {
            scanForHighways();
            scanCooldown = SCAN_INTERVAL_TICKS;
        } else {
            scanCooldown--;
        }

        buildClogPattern();
        queuePlacements();
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (mc.player == null || mc.world == null) return;
        if (!renderGhosts.get()) return;
        if (clogNodes.isEmpty()) return;

        long now = System.currentTimeMillis();
        Vec3d playerPos = mc.player.getPos();

        for (ClogNode node : clogNodes.values()) {
            Vec3d center = Vec3d.ofCenter(node.pos);
            double dist = center.distanceTo(playerPos);
            if (dist > MAX_GHOST_RENDER_DISTANCE) continue;

            double distFactor = 1.0 - (dist / MAX_GHOST_RENDER_DISTANCE);
            distFactor = MathHelper.clamp(distFactor, 0.0, 1.0);
            if (distFactor <= 0.01) continue;

            boolean hasScheduledPulse = node.scheduled && renderScheduledPulse.get();
            double scheduledLifeFactor = 1.0;

            if (hasScheduledPulse && SCHEDULED_FADE_OUT_MS > 0.0) {
                double age = now - node.scheduledAtMs;
                if (age >= SCHEDULED_FADE_OUT_MS) {
                    hasScheduledPulse = false;
                } else {
                    scheduledLifeFactor = 1.0 - (age / SCHEDULED_FADE_OUT_MS);
                }
            }

            if (hasScheduledPulse) {
                SettingColor baseScheduled = scheduledColor.get();
                double pulseFactor = 1.0;

                if (PULSE_PERIOD_MS > 0.0) {
                    double t = (now - node.scheduledAtMs) / PULSE_PERIOD_MS;
                    pulseFactor = 0.5 + 0.5 * Math.sin(t * 2.0 * Math.PI);
                }

                double alphaFactor = distFactor * scheduledLifeFactor;
                if (FADE_TIME_MS > 0.0) {
                    double nodeTimeFactor = MathHelper.clamp((now - node.firstSeenMs) / FADE_TIME_MS, 0.0, 1.0);
                    alphaFactor *= nodeTimeFactor;
                }

                if (alphaFactor > 0.01) {
                    int a = (int) (baseScheduled.a * alphaFactor * pulseFactor);
                    if (a > 0) {
                        SettingColor fill = new SettingColor(
                            baseScheduled.r,
                            baseScheduled.g,
                            baseScheduled.b,
                            a
                        );
                        event.renderer.box(node.pos, fill, fill, ShapeMode.Sides, 0);
                    }
                }
            }

            if (!renderPreviewOutlines.get()) continue;
            if (node.placed) continue;

            SettingColor baseOutline = previewOutlineColor.get();
            int outlineAlpha = (int) (baseOutline.a * distFactor);
            if (outlineAlpha <= 0) continue;

            SettingColor outline = new SettingColor(
                baseOutline.r,
                baseOutline.g,
                baseOutline.b,
                outlineAlpha
            );

            SettingColor transparent = new SettingColor(0, 0, 0, 0);
            event.renderer.box(node.pos, transparent, outline, ShapeMode.Lines, 0);
        }
    }

    private void scanForHighways() {
        if (mc.player == null || mc.world == null) return;

        ClientPlayerEntity player = mc.player;
        BlockPos origin = player.getBlockPos();
        int baseY = origin.getY() - 1;

        int yMin = baseY - 1;
        int yMax = baseY + 1;

        long now = System.currentTimeMillis();
        Set<Long> seenThisScan = new HashSet<>();

        for (int y = yMin; y <= yMax; y++) {
            for (int dx = -SCAN_RADIUS; dx <= SCAN_RADIUS; dx++) {
                int x = origin.getX() + dx;

                for (int dz = -SCAN_RADIUS; dz <= SCAN_RADIUS; dz++) {
                    int z = origin.getZ() + dz;
                    BlockPos p = new BlockPos(x, y, z);

                    if (mc.world.getBlockState(p).getBlock() != Blocks.OBSIDIAN) continue;

                    for (int[] dir : DIRS_8) {
                        Highway h = buildHighwaySlice(
                            p, y, dir[0], dir[1], -dir[1], dir[0]
                        );
                        if (h == null) continue;

                        long sig = sliceSignature(h);
                        if (!seenThisScan.add(sig)) continue;

                        HighwayEntry entry = highwayMap.get(sig);
                        if (entry == null) {
                            highwayMap.put(sig, new HighwayEntry(h, now));
                        } else {
                            entry.lastSeenCleanMs = now;
                            entry.dirtyUntilMs = null;
                        }
                    }
                }
            }
        }

        Iterator<Map.Entry<Long, HighwayEntry>> it = highwayMap.entrySet().iterator();
        while (it.hasNext()) {
            HighwayEntry entry = it.next().getValue();

            if (seenThisScan.contains(sliceSignature(entry.highway))) {
                entry.dirtyUntilMs = null;
                continue;
            }

            if (SLICE_TIMEOUT_MS <= 0.0) {
                it.remove();
            } else if (entry.dirtyUntilMs == null) {
                entry.dirtyUntilMs = now + (long) SLICE_TIMEOUT_MS;
            } else if (now > entry.dirtyUntilMs) {
                it.remove();
            }
        }
    }

    private long sliceSignature(Highway h) {
        long key = 0L;

        int dirIndex = 0;
        for (int i = 0; i < DIRS_8.length; i++) {
            if (DIRS_8[i][0] == h.dirX && DIRS_8[i][1] == h.dirZ) {
                dirIndex = i;
                break;
            }
        }

        key |= (((long) h.center.getX()) & 0x3FFFFFFL);
        key |= ((((long) h.center.getZ()) & 0x3FFFFFFL) << 26);
        key |= (((long) (h.y & 0xFF)) << 52);
        key |= (((long) dirIndex & 0xF) << 60);

        return key;
    }

    private Highway buildHighwaySlice(BlockPos center, int y, int dirX, int dirZ, int rightX, int rightZ) {
        if (mc.world == null) return null;

        if (mc.world.getBlockState(center).getBlock() != Blocks.OBSIDIAN) return null;
        if (!mc.world.getBlockState(center.up()).isAir()) return null;

        int wMin = 0;
        int wMax = 0;

        for (int step = 1; step <= 8; step++) {
            if (mc.world.getBlockState(center.add(-rightX * step, 0, -rightZ * step)).getBlock() == Blocks.OBSIDIAN)
                wMin = -step;
            else break;
        }

        for (int step = 1; step <= 8; step++) {
            if (mc.world.getBlockState(center.add(rightX * step, 0, rightZ * step)).getBlock() == Blocks.OBSIDIAN)
                wMax = step;
            else break;
        }

        if (wMax - wMin + 1 < 3) return null;

        BlockPos leftRailPos  = center.add(rightX * (wMin - 1), 0, rightZ * (wMin - 1)).up();
        BlockPos rightRailPos = center.add(rightX * (wMax + 1), 0, rightZ * (wMax + 1)).up();

        if (mc.world.getBlockState(leftRailPos).getBlock() != Blocks.OBSIDIAN) return null;
        if (mc.world.getBlockState(rightRailPos).getBlock() != Blocks.OBSIDIAN) return null;

        for (int w = wMin; w <= wMax; w++) {
            if (!mc.world.getBlockState(center.add(rightX * w, 0, rightZ * w).up()).isAir())
                return null;
        }

        for (int w = wMin; w <= wMax; w++) {
            BlockPos floor = center.add(rightX * w, 0, rightZ * w);
            if (!mc.world.getBlockState(floor.add(0, 2, 0)).isAir()) return null;
            if (!mc.world.getBlockState(floor.add(0, 3, 0)).isAir()) return null;
        }

        return new Highway(center, y, dirX, dirZ, rightX, rightZ, wMin, wMax);
    }

    private void buildClogPattern() {
        if (mc.player == null || mc.world == null) return;
        long now = System.currentTimeMillis();

        if (highwayMap.isEmpty()) {
            clogNodes.clear();
            return;
        }

        Vec3d playerPos = mc.player.getPos();
        double pruneDistSq = (MAX_GHOST_RENDER_DISTANCE + 4.0) * (MAX_GHOST_RENDER_DISTANCE + 4.0);

        clogNodes.entrySet().removeIf(e ->
            Vec3d.ofCenter(e.getKey()).squaredDistanceTo(playerPos) > pruneDistSq
        );

        Set<BlockPos> desired = new HashSet<>();

        for (HighwayEntry entry : highwayMap.values()) {
            if (!entry.isAlive(now)) continue;
            Highway h = entry.highway;

            for (int w = h.wMin; w <= h.wMax; w++) {
                BlockPos floorPos = h.center.add(h.rightX * w, 0, h.rightZ * w);
                if (!patternMatches(h, floorPos)) continue;

                for (int i = 1; i <= 3; i++) {
                    BlockPos clogPos = floorPos.up(i);
                    if (Vec3d.ofCenter(clogPos).distanceTo(playerPos) > MAX_GHOST_RENDER_DISTANCE) continue;
                    if (!shouldHaveClog(floorPos, clogPos)) continue;

                    desired.add(clogPos);
                    clogNodes.computeIfAbsent(clogPos, p -> new ClogNode(p, now));
                }
            }
        }

        clogNodes.keySet().retainAll(desired);
    }

    private boolean shouldHaveClog(BlockPos floorPos, BlockPos clogPos) {
        BlockState base = mc.world.getBlockState(floorPos);
        if (base.getBlock() != Blocks.OBSIDIAN) return false;

        BlockState above = mc.world.getBlockState(clogPos);
        return above.isAir() || above.isReplaceable();
    }

    private boolean patternMatches(Highway h, BlockPos floorPos) {
        if (pattern.get() == PatternMode.FULL) return true;
        if (pattern.get() == PatternMode.CHECKER)
            return (((floorPos.getX() + floorPos.getZ()) & 1) == 0);
        return true;
    }

    private void queuePlacements() {
        if (mc.player == null || mc.world == null) return;

        Vec3d playerPos = mc.player.getPos();
        Vec3d forward = getPlayerForwardVector(mc.player);
        long now = System.currentTimeMillis();

        for (ClogNode node : clogNodes.values()) {
            BlockState state = mc.world.getBlockState(node.pos);
            if (!state.isAir() && !state.isReplaceable()) {
                if (!node.placed) {
                    node.placed = true;
                    node.placedAtMs = now;
                }
                continue;
            }

            if (node.placed) continue;

            Vec3d delta = Vec3d.ofCenter(node.pos).subtract(playerPos);
            if (delta.length() > PLACEMENT_RANGE) continue;

            double dot = forward.x * delta.x + forward.z * delta.z;
            if (dot >= 0.0 || -dot < START_BEHIND_DISTANCE) continue;

            if (queuePlacement(node.pos) && !node.scheduled) {
                node.scheduled = true;
                node.scheduledAtMs = now;
            }
        }
    }

    private boolean queuePlacement(BlockPos pos) {
        if (GriefKit.PLACEMENT == null) return false;
        try {
            GriefKit.PLACEMENT.enqueue(new PlacementStep(pos, Blocks.OBSIDIAN));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Vec3d getPlayerForwardVector(ClientPlayerEntity player) {
        float yawRad = (float) Math.toRadians(player.getYaw());
        return new Vec3d(-MathHelper.sin(yawRad), 0, MathHelper.cos(yawRad)).normalize();
    }
}

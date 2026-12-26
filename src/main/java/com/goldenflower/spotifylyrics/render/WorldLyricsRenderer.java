package com.goldenflower.spotifylyrics.render;

import com.goldenflower.spotifylyrics.config.LyricsConfig;
import com.goldenflower.spotifylyrics.lyrics.LyricLine;
import com.goldenflower.spotifylyrics.lyrics.LyricsProvider;
import com.goldenflower.spotifylyrics.spotify.TrackInfo;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Spawns each lyric line in 3D world space strictly in front of the player (never behind their back),
 * dynamically adapting distance, cone width, height, and scale to standing, walking, sprinting,
 * swimming, or elytra flight while keeping each spawned line unattached in the world.
 */
public class WorldLyricsRenderer {

    private static final int MAX_LINE_WIDTH_PX = 185;
    private static final int LINE_SPACING_PX = 11;
    private static final int MAX_ACTIVE_NODES = 8;

    private static final int COLOR_SPOTIFY_GREEN = 0x1ED760;
    private static final int COLOR_WHITE = 0xFFFFFF;
    private static final int COLOR_UPCOMING_WORD = 0xB8C5D4;
    private static final int COLOR_SUNG_WORD = 0xF3F7FB;
    private static final int COLOR_FADED_LINE = 0xDCE5EE;
    private static final int COLOR_OUTLINE_BASE = 0x0A0E12;

    // Alternating normalized azimuth fractions in [-1.0, +1.0] across the forward cone
    private static final double[] SCATTER_FRACS = {
            -0.82, 0.76, -0.38, 0.94, 0.34, -0.96, -0.14, 0.60
    };

    private final LyricsConfig config;

    private volatile TrackInfo track;
    private volatile List<LyricLine> lyrics = List.of();
    private volatile boolean visible = true;

    private long lastFrameNanos = 0L;
    private float animTime = 0f;

    // Smoothed player kinematics for walking / sprinting / flight adaptation
    private Vec3 lastPlayerPos = null;
    private double smoothedSpeedBps = 0.0;
    private Vec3 smoothedMoveDir = Vec3.ZERO;

    private String lastTrackId = "";
    private int lastLineIndex = -2;
    private String lastLineText = "";
    private int spawnCounter = 0;
    private float lastRepositionTime = -10f;

    private final List<WorldLyricNode> nodes = new ArrayList<>();

    private record WrappedRow(List<WordRender> words, int totalWidthPx) {}

    private record WordRender(String text, int xOffsetPx, int widthPx, float startFrac, float endFrac) {}

    private record ForwardFrame(
            Vec3 eyePos,
            Vec3 camHorizFwd,
            Vec3 playerHorizFwd,
            Vec3 spawnFwd,
            boolean cameraFacingPlayerFront,
            double adaptiveDist,
            float scaleBoost,
            float pitchDeg
    ) {}

    private static final class WorldLyricNode {
        final int lineIndex;
        final LyricLine lyricLine;
        final long estDurationMs;
        final boolean isBanner;
        final float spawnTimeSec;
        final float scaleMult;
        final float bobPhase;
        final Vec3 driftVel;

        Vec3 worldPos;
        float endedAtSec = -1f;
        float maxLingerSec;

        WorldLyricNode(int lineIndex, LyricLine lyricLine, long estDurationMs, boolean isBanner,
                       Vec3 worldPos, Vec3 driftVel, float spawnTimeSec, float scaleMult,
                       float bobPhase, float maxLingerSec) {
            this.lineIndex = lineIndex;
            this.lyricLine = lyricLine;
            this.estDurationMs = estDurationMs;
            this.isBanner = isBanner;
            this.worldPos = worldPos;
            this.driftVel = driftVel;
            this.spawnTimeSec = spawnTimeSec;
            this.scaleMult = scaleMult;
            this.bobPhase = bobPhase;
            this.maxLingerSec = maxLingerSec;
        }

        void markEnded(float timeSec, float lingerSec) {
            if (endedAtSec < 0f) {
                endedAtSec = timeSec;
                maxLingerSec = lingerSec;
            }
        }
    }

    public WorldLyricsRenderer(LyricsConfig config) {
        this.config = config;
    }

    public void setTrack(TrackInfo track, List<LyricLine> newLyrics) {
        this.track = track;
        if (newLyrics != null) {
            this.lyrics = newLyrics;
        }
    }

    public boolean isVisible() {
        return visible;
    }

    public void setVisible(boolean visible) {
        this.visible = visible;
    }

    public void resetAnchor() {
        nodes.clear();
        lastLineIndex = -2;
        lastLineText = "";
        lastPlayerPos = null;
        smoothedSpeedBps = 0.0;
    }

    public void onCollectSubmits(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null || !visible) {
            nodes.clear();
            lastFrameNanos = 0L;
            lastPlayerPos = null;
            return;
        }

        LevelRenderState levelState = context.levelState();
        CameraRenderState camState = levelState.cameraRenderState;
        if (camState == null || !camState.initialized || camState.pos == null) {
            return;
        }

        long nowNanos = System.nanoTime();
        float dt = lastFrameNanos == 0L
                ? 0.016f
                : Mth.clamp((nowNanos - lastFrameNanos) / 1_000_000_000f, 0.0005f, 0.05f);
        lastFrameNanos = nowNanos;
        animTime += dt;

        updateKinematics(player, camState, dt);
        ForwardFrame frame = buildForwardFrame(player, camState);

        TrackInfo t = track;
        boolean isPlaying = t != null && t.isPlaying();
        long progressMs = t != null ? Math.max(0L, t.estimatedProgressMs() + config.offsetMs) : 0L;

        if (!isPlaying || t == null) {
            for (WorldLyricNode node : nodes) {
                node.markEnded(animTime, Math.min(1.4f, config.lingerSeconds));
            }
        } else {
            if (!t.id().equals(lastTrackId)) {
                lastTrackId = t.id();
                lastLineIndex = -2;
                lastLineText = "";
                for (WorldLyricNode node : nodes) {
                    node.markEnded(animTime, 0.9f);
                }
                if (config.showTrackBanner) {
                    spawnTrackBannerNode(level, camState, frame, t);
                }
            }

            List<LyricLine> allLines = lyrics;
            int curIdx = LyricsProvider.findCurrentIndex(allLines, progressMs);
            LyricLine current = curIdx >= 0 ? allLines.get(curIdx) : null;
            LyricLine next = LyricsProvider.findNextLine(allLines, progressMs);
            String currentText = current != null ? current.text().trim() : "";

            if (curIdx != lastLineIndex || !currentText.equals(lastLineText)) {
                for (WorldLyricNode node : nodes) {
                    if (!node.isBanner && node.endedAtSec < 0f) {
                        node.markEnded(animTime, config.lingerSeconds);
                    }
                }
                lastLineIndex = curIdx;
                lastLineText = currentText;

                if (current != null && !currentText.isBlank()) {
                    long estDur = estimateLineDurationMs(current, next);
                    spawnLyricNode(level, camState, frame, curIdx, current, estDur);
                }
            } else if (current != null && !currentText.isBlank()) {
                // If sprinting/flying rapidly past the active line while it still has time left,
                // dissolve the passed copy and project the continuation ahead in the player's path.
                reprojectIfPassedWhileRunning(level, camState, frame, curIdx, current, next, progressMs);
            }
        }

        // Update independent node drift & prune expired nodes
        Iterator<WorldLyricNode> it = nodes.iterator();
        while (it.hasNext()) {
            WorldLyricNode node = it.next();
            node.worldPos = node.worldPos.add(
                    node.driftVel.x * dt,
                    node.driftVel.y * dt,
                    node.driftVel.z * dt
            );
            if (node.endedAtSec >= 0f && (animTime - node.endedAtSec) >= node.maxLingerSec) {
                it.remove();
            }
        }

        if (nodes.isEmpty()) {
            return;
        }

        PoseStack poseStack = context.poseStack();
        SubmitNodeCollector collector = context.submitNodeCollector();
        Font font = mc.font;
        Font.DisplayMode displayMode = config.seeThroughWalls
                ? Font.DisplayMode.SEE_THROUGH
                : Font.DisplayMode.NORMAL;

        for (WorldLyricNode node : nodes) {
            renderNode(node, poseStack, collector, font, camState, displayMode, progressMs);
        }
    }

    private void updateKinematics(LocalPlayer player, CameraRenderState camState, float dt) {
        Vec3 pos = player.getPosition(camState.cameraEntityPartialTicks);
        if (lastPlayerPos == null) {
            lastPlayerPos = pos;
            smoothedSpeedBps = 0.0;
            return;
        }

        double dx = pos.x - lastPlayerPos.x;
        double dz = pos.z - lastPlayerPos.z;
        double stepDist = Math.hypot(dx, dz);
        lastPlayerPos = pos;

        // Ignore sudden teleports
        if (stepDist > 12.0) {
            smoothedSpeedBps = 0.0;
            return;
        }

        double instSpeedBps = stepDist / Math.max(0.001, dt);
        double blend = 1.0 - Math.exp(-8.5 * dt);
        smoothedSpeedBps = Mth.lerp(blend, smoothedSpeedBps, instSpeedBps);

        if (stepDist > 0.002) {
            Vec3 instDir = new Vec3(dx / stepDist, 0.0, dz / stepDist);
            if (smoothedMoveDir.lengthSqr() < 0.001) {
                smoothedMoveDir = instDir;
            } else {
                Vec3 mixed = smoothedMoveDir.lerp(instDir, Math.min(1.0, 10.0 * dt));
                double len = mixed.horizontalDistance();
                if (len > 0.001) {
                    smoothedMoveDir = new Vec3(mixed.x / len, 0.0, mixed.z / len);
                }
            }
        }
    }

    private ForwardFrame buildForwardFrame(LocalPlayer player, CameraRenderState camState) {
        float pt = camState.cameraEntityPartialTicks;
        Vec3 playerPos = player.getPosition(pt);
        Vec3 eyePos = playerPos.add(0.0, player.getEyeHeight(), 0.0);

        double playerYawRad = Math.toRadians(player.getViewYRot(pt));
        Vec3 playerHorizFwd = new Vec3(-Math.sin(playerYawRad), 0.0, Math.cos(playerYawRad));

        double camYawRad = Math.toRadians(camState.yRot);
        Vec3 camHorizFwd = new Vec3(-Math.sin(camYawRad), 0.0, Math.cos(camYawRad));

        boolean cameraFacingPlayerFront = camHorizFwd.dot(playerHorizFwd) > 0.15;

        // Base spawn direction is always in front of the player (never behind their back).
        // When running forward or diagonally forward, blend smoothly toward movement vector.
        Vec3 spawnFwd = playerHorizFwd;
        if (smoothedSpeedBps > 1.2 && smoothedMoveDir.lengthSqr() > 0.5) {
            double forwardAlign = smoothedMoveDir.dot(playerHorizFwd);
            if (forwardAlign > 0.30) {
                double weight = Mth.clamp((smoothedSpeedBps - 1.2) / 5.0, 0.0, 0.55);
                Vec3 blended = playerHorizFwd.lerp(smoothedMoveDir, weight);
                double len = blended.horizontalDistance();
                if (len > 0.001) {
                    spawnFwd = new Vec3(blended.x / len, 0.0, blended.z / len);
                }
            }
        }

        // Adapt spawn distance to movement speed (standing -> walking -> sprinting -> elytra/mount)
        double effectiveSpeed = smoothedSpeedBps;
        if (player.isSprinting()) {
            effectiveSpeed = Math.max(effectiveSpeed, 5.2);
        }
        if (player.isFallFlying()) {
            effectiveSpeed = Math.max(effectiveSpeed, 11.0);
        }

        double sprintBonus = player.isSprinting() ? 0.75 : 0.0;
        double adaptiveDist = Mth.clamp(
                config.distance + effectiveSpeed * 0.42 + sprintBonus,
                config.distance,
                Math.max(config.distance, 10.5)
        );

        // Compensate font scale when spawning farther ahead at higher speeds
        double distRatio = adaptiveDist / Math.max(1.5, config.distance);
        float scaleBoost = Mth.clamp(1.0f + (float) (distRatio - 1.0) * 0.42f, 1.0f, 1.55f);

        float pitchDeg = player.getViewXRot(pt);

        return new ForwardFrame(
                eyePos,
                camHorizFwd,
                playerHorizFwd,
                spawnFwd,
                cameraFacingPlayerFront,
                adaptiveDist,
                scaleBoost,
                pitchDeg
        );
    }

    private void reprojectIfPassedWhileRunning(ClientLevel level, CameraRenderState camState,
                                               ForwardFrame frame, int curIdx, LyricLine current,
                                               LyricLine next, long progressMs) {
        if ((animTime - lastRepositionTime) < 0.75f) {
            return;
        }
        WorldLyricNode activeNode = null;
        for (WorldLyricNode node : nodes) {
            if (!node.isBanner && node.endedAtSec < 0f && node.lineIndex == curIdx) {
                activeNode = node;
                break;
            }
        }
        if (activeNode == null) {
            return;
        }

        float nodeAge = animTime - activeNode.spawnTimeSec;
        if (nodeAge < 0.35f) {
            return;
        }

        long estDur = activeNode.estDurationMs;
        long elapsedInLine = Math.max(0L, progressMs - current.startMs());
        long remainingMs = estDur - elapsedInLine;
        if (remainingMs < 650L) {
            return;
        }

        Vec3 fromPlayer = activeNode.worldPos.subtract(frame.eyePos());
        double horizFwdDot = fromPlayer.x * frame.playerHorizFwd().x + fromPlayer.z * frame.playerHorizFwd().z;

        // Only reproject if the active line actually slipped behind the player's back while sprinting/moving
        boolean slippedBehindPlayer = horizFwdDot < -0.25;
        boolean slippedBehindCam = frame.cameraFacingPlayerFront()
                && ((activeNode.worldPos.x - camState.pos.x) * frame.camHorizFwd().x
                + (activeNode.worldPos.z - camState.pos.z) * frame.camHorizFwd().z) < -0.15;

        if (slippedBehindPlayer || slippedBehindCam) {
            activeNode.markEnded(animTime, 0.35f);
            lastRepositionTime = animTime;
            long remDur = estimateLineDurationMs(current, next);
            spawnLyricNode(level, camState, frame, curIdx, current, remDur);
        }
    }

    private void renderNode(WorldLyricNode node, PoseStack poseStack, SubmitNodeCollector collector,
                            Font font, CameraRenderState camState, Font.DisplayMode displayMode,
                            long progressMs) {
        float age = Math.max(0f, animTime - node.spawnTimeSec);
        float enterProgress = Mth.clamp(age / 0.32f, 0f, 1f);
        float enterEased = easeOutCubic(enterProgress);

        float alpha = Mth.clamp(enterEased * 1.15f, 0f, 1f);
        float fadeScale = 1f;
        if (node.endedAtSec >= 0f) {
            float endedAge = Math.max(0f, animTime - node.endedAtSec);
            float fadeFrac = Mth.clamp(endedAge / Math.max(0.2f, node.maxLingerSec), 0f, 1f);
            float fadeCurve = fadeFrac < 0.35f
                    ? Mth.lerp(fadeFrac / 0.35f, 1f, 0.72f)
                    : 0.72f * (1f - (fadeFrac - 0.35f) / 0.65f);
            alpha *= Mth.clamp(fadeCurve * fadeCurve + 0.15f * (1f - fadeFrac), 0f, 1f);
            fadeScale = 1f - fadeFrac * 0.14f;
        }

        if (alpha < 0.03f) {
            return;
        }

        double bobY = Math.sin(animTime * 1.7 + node.bobPhase) * 0.035;
        double enterLiftY = (enterEased - 1.0) * 0.18;
        Vec3 pos = node.worldPos.add(0.0, bobY + enterLiftY, 0.0);

        double distSq = pos.distanceToSqr(camState.pos);
        if (distSq > 900.0) {
            return;
        }
        if (distSq > 484.0) {
            float distFade = 1f - (float) ((Math.sqrt(distSq) - 22.0) / 8.0);
            alpha *= Mth.clamp(distFade, 0f, 1f);
            if (alpha < 0.03f) return;
        }

        Vec3 rel = pos.subtract(camState.pos);
        poseStack.pushPose();
        poseStack.translate(rel.x, rel.y, rel.z);
        poseStack.rotate(camState.orientation);

        float worldScale = 0.022f * config.scale * node.scaleMult * fadeScale * (0.86f + 0.14f * enterEased);
        poseStack.scale(worldScale, -worldScale, worldScale);

        if (node.isBanner) {
            submitWrappedPlain(
                    collector, font, poseStack,
                    node.lyricLine.text(),
                    withAlpha(COLOR_SPOTIFY_GREEN, alpha * 0.92f),
                    withAlpha(COLOR_OUTLINE_BASE, alpha * 0.85f),
                    displayMode
            );
        } else {
            boolean isCurrentlyActive = node.endedAtSec < 0f;
            if (isCurrentlyActive && config.wordAnimation && !node.lyricLine.words().isEmpty()) {
                float lineProgress = Mth.clamp(
                        (float) (progressMs - node.lyricLine.startMs()) / Math.max(1f, node.estDurationMs),
                        0f, 1f
                );
                submitKineticWords(
                        collector, font, poseStack,
                        node.lyricLine, lineProgress, alpha, displayMode
                );
            } else {
                int baseRgb = isCurrentlyActive ? COLOR_WHITE : COLOR_FADED_LINE;
                submitWrappedPlain(
                        collector, font, poseStack,
                        node.lyricLine.text(),
                        withAlpha(baseRgb, alpha),
                        withAlpha(COLOR_OUTLINE_BASE, alpha * 0.88f),
                        displayMode
                );
            }
        }

        poseStack.popPose();
    }

    private void spawnLyricNode(ClientLevel level, CameraRenderState camState, ForwardFrame frame,
                                int lineIndex, LyricLine lyricLine, long estDurationMs) {
        Vec3 spawnPos = pickSpawnPosition(level, camState, frame, false);
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        Vec3 drift = new Vec3(
                (rng.nextDouble() - 0.5) * 0.030,
                0.030 + rng.nextDouble() * 0.028,
                (rng.nextDouble() - 0.5) * 0.030
        );
        float scaleVar = (0.96f + rng.nextFloat() * 0.10f) * frame.scaleBoost();
        float bobPhase = rng.nextFloat() * (float) (Math.PI * 2.0);

        nodes.add(new WorldLyricNode(
                lineIndex,
                lyricLine,
                estDurationMs,
                false,
                spawnPos,
                drift,
                animTime,
                scaleVar,
                bobPhase,
                config.lingerSeconds
        ));
        trimExcessNodes();
    }

    private void spawnTrackBannerNode(ClientLevel level, CameraRenderState camState, ForwardFrame frame,
                                      TrackInfo t) {
        Vec3 spawnPos = pickSpawnPosition(level, camState, frame, true);
        WorldLyricNode banner = new WorldLyricNode(
                -1,
                new LyricLine(0L, t.displayLine()),
                4000L,
                true,
                spawnPos,
                new Vec3(0.0, 0.042, 0.0),
                animTime,
                0.82f * frame.scaleBoost(),
                0f,
                4.2f
        );
        banner.markEnded(animTime, 4.2f);
        nodes.add(banner);
        trimExcessNodes();
    }

    private void trimExcessNodes() {
        while (nodes.size() > MAX_ACTIVE_NODES) {
            nodes.removeFirst();
        }
    }

    private Vec3 pickSpawnPosition(ClientLevel level, CameraRenderState camState, ForwardFrame frame, boolean isBanner) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        int idx = spawnCounter++;

        // Narrow the horizontal cone as speed increases so text never slips sideways behind the player
        double speedNorm = Mth.clamp(smoothedSpeedBps / 7.5, 0.0, 1.0);
        double maxConeDeg = switch (config.displayMode) {
            case SCATTER -> Mth.lerp(speedNorm, 44.0, 20.0);
            case TRAIL -> Mth.lerp(speedNorm, 32.0, 17.0);
            case ARC -> Mth.lerp(speedNorm, 58.0, 28.0);
        };

        // Follow gentle view pitch (e.g. climbing hills, descending, or gliding)
        double pitchBiasY = Mth.clamp(
                -Math.sin(Math.toRadians(frame.pitchDeg())) * frame.adaptiveDist() * 0.42,
                -0.85,
                1.65
        );

        Vec3 bestCandidate = null;
        double bestMinDistSq = -1.0;

        int attempts = 8;
        for (int attempt = 0; attempt < attempts; attempt++) {
            Vec3 candidate = switch (config.displayMode) {
                case SCATTER -> sampleScatterCandidate(frame, maxConeDeg, pitchBiasY, idx, attempt, isBanner, rng);
                case TRAIL -> sampleTrailCandidate(frame, maxConeDeg, pitchBiasY, idx, attempt, isBanner, rng);
                case ARC -> sampleArcCandidate(frame, maxConeDeg, pitchBiasY, idx, attempt, isBanner, rng);
            };

            candidate = nudgeOutOfSolidBlocks(level, frame.eyePos(), candidate);
            candidate = enforceForwardHemisphere(camState, frame, candidate, pitchBiasY);

            double minDistSq = Double.MAX_VALUE;
            for (WorldLyricNode existing : nodes) {
                double dSq = existing.worldPos.distanceToSqr(candidate);
                if (dSq < minDistSq) {
                    minDistSq = dSq;
                }
            }
            if (nodes.isEmpty() || minDistSq > bestMinDistSq) {
                bestMinDistSq = minDistSq;
                bestCandidate = candidate;
            }
        }

        return bestCandidate != null
                ? bestCandidate
                : frame.eyePos().add(frame.spawnFwd().scale(frame.adaptiveDist())).add(0.0, config.heightOffset + pitchBiasY, 0.0);
    }

    private Vec3 sampleScatterCandidate(ForwardFrame frame, double maxConeDeg, double pitchBiasY,
                                        int idx, int attempt, boolean isBanner, ThreadLocalRandom rng) {
        double frac = SCATTER_FRACS[(idx + attempt) % SCATTER_FRACS.length];
        double jitterDeg = (rng.nextDouble() - 0.5) * (maxConeDeg * 0.30);
        double angleDeg = Mth.clamp(frac * maxConeDeg + jitterDeg, -maxConeDeg, maxConeDeg);

        Vec3 dir = rotateHorizontal(frame.spawnFwd(), Math.toRadians(angleDeg));
        double dist = frame.adaptiveDist() * (0.90 + rng.nextDouble() * 0.34);
        double yOff = isBanner
                ? (0.75 + config.heightOffset + pitchBiasY)
                : (config.heightOffset + pitchBiasY - 0.25 + rng.nextDouble() * 1.10);

        return frame.eyePos().add(dir.x * dist, yOff, dir.z * dist);
    }

    private Vec3 sampleTrailCandidate(ForwardFrame frame, double maxConeDeg, double pitchBiasY,
                                      int idx, int attempt, boolean isBanner, ThreadLocalRandom rng) {
        int side = ((idx + attempt) % 2 == 0) ? 1 : -1;
        double angleDeg = side * (maxConeDeg * (0.55 + rng.nextDouble() * 0.42));
        Vec3 dir = rotateHorizontal(frame.spawnFwd(), Math.toRadians(angleDeg));

        double dist = frame.adaptiveDist() * (0.92 + rng.nextDouble() * 0.30);
        double yOff = isBanner
                ? (0.72 + config.heightOffset + pitchBiasY)
                : (config.heightOffset + pitchBiasY - 0.20 + rng.nextDouble() * 0.95);

        return frame.eyePos().add(dir.x * dist, yOff, dir.z * dist);
    }

    private Vec3 sampleArcCandidate(ForwardFrame frame, double maxConeDeg, double pitchBiasY,
                                    int idx, int attempt, boolean isBanner, ThreadLocalRandom rng) {
        // Sweeps cleanly left-to-right across the forward arc without ever crossing behind
        double phase = ((idx * 0.61803398875) + attempt * 0.29) % 1.0;
        double signed = (phase * 2.0 - 1.0);
        double jitterDeg = (rng.nextDouble() - 0.5) * 10.0;
        double angleDeg = Mth.clamp(signed * maxConeDeg + jitterDeg, -maxConeDeg, maxConeDeg);

        Vec3 dir = rotateHorizontal(frame.spawnFwd(), Math.toRadians(angleDeg));
        double dist = frame.adaptiveDist() * (0.88 + rng.nextDouble() * 0.36);
        double yOff = isBanner
                ? (0.78 + config.heightOffset + pitchBiasY)
                : (config.heightOffset + pitchBiasY - 0.28 + rng.nextDouble() * 1.15);

        return frame.eyePos().add(dir.x * dist, yOff, dir.z * dist);
    }

    /**
     * Guarantees the chosen point lies strictly in front of the player (and in front of the camera
     * in 1st-person / normal 3rd-person), even after block collision adjustments.
     */
    private Vec3 enforceForwardHemisphere(CameraRenderState camState, ForwardFrame frame,
                                          Vec3 candidate, double pitchBiasY) {
        double dx = candidate.x - frame.eyePos().x;
        double dz = candidate.z - frame.eyePos().z;
        double horizLen = Math.hypot(dx, dz);

        boolean validInFrontOfPlayer = false;
        if (horizLen > 0.5) {
            double dotPlayer = (dx * frame.playerHorizFwd().x + dz * frame.playerHorizFwd().z) / horizLen;
            validInFrontOfPlayer = dotPlayer >= 0.48;
        }

        boolean validInFrontOfCam = true;
        if (frame.cameraFacingPlayerFront()) {
            double cdx = candidate.x - camState.pos.x;
            double cdz = candidate.z - camState.pos.z;
            double cLen = Math.hypot(cdx, cdz);
            validInFrontOfCam = cLen > 0.5
                    && ((cdx * frame.camHorizFwd().x + cdz * frame.camHorizFwd().z) / cLen) >= 0.42;
        }

        if (validInFrontOfPlayer && validInFrontOfCam) {
            return candidate;
        }

        // Fallback safely in front of the player along spawnFwd
        return new Vec3(
                frame.eyePos().x + frame.spawnFwd().x * frame.adaptiveDist(),
                frame.eyePos().y + config.heightOffset + pitchBiasY + 0.15,
                frame.eyePos().z + frame.spawnFwd().z * frame.adaptiveDist()
        );
    }

    private static Vec3 rotateHorizontal(Vec3 v, double rad) {
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        return new Vec3(v.x * cos - v.z * sin, 0.0, v.x * sin + v.z * cos);
    }

    private static Vec3 nudgeOutOfSolidBlocks(ClientLevel level, Vec3 eyePos, Vec3 candidate) {
        BlockPos bp = BlockPos.containing(candidate);
        if (!level.getBlockState(bp).isSolidRender()) {
            return candidate;
        }
        Vec3 lifted = candidate.add(0.0, 0.9, 0.0);
        if (!level.getBlockState(BlockPos.containing(lifted)).isSolidRender()) {
            return lifted;
        }
        return eyePos.lerp(candidate, 0.55);
    }

    private void submitKineticWords(SubmitNodeCollector collector, Font font, PoseStack poseStack,
                                    LyricLine line, float lineProgress, float alpha,
                                    Font.DisplayMode displayMode) {
        List<WrappedRow> rows = layoutWrappedWords(font, line.words());
        if (rows.isEmpty()) return;

        float startY = -((rows.size() - 1) * LINE_SPACING_PX) * 0.5f;

        for (int r = 0; r < rows.size(); r++) {
            WrappedRow row = rows.get(r);
            float rowY = startY + r * LINE_SPACING_PX;
            float rowLeftX = -row.totalWidthPx() * 0.5f;

            for (WordRender wr : row.words()) {
                float wordCenterX = rowLeftX + wr.xOffsetPx() + wr.widthPx() * 0.5f;

                boolean isActive = lineProgress >= wr.startFrac() && lineProgress <= wr.endFrac();
                boolean isSung = lineProgress > wr.endFrac();

                float bounceY = 0f;
                float wordScale = 1f;
                int rgb;

                if (isActive) {
                    float span = Math.max(0.02f, wr.endFrac() - wr.startFrac());
                    float u = Mth.clamp((lineProgress - wr.startFrac()) / span, 0f, 1f);
                    float pulse = (float) Math.sin(u * Math.PI);
                    bounceY = -pulse * 3.1f;
                    wordScale = 1f + pulse * 0.15f;
                    rgb = lerpRgb(COLOR_SPOTIFY_GREEN, COLOR_WHITE, 0.25f + 0.55f * pulse);
                } else if (isSung) {
                    rgb = COLOR_SUNG_WORD;
                } else {
                    rgb = COLOR_UPCOMING_WORD;
                }

                float wordAlpha = isSung || isActive ? alpha : alpha * 0.84f;
                int color = withAlpha(rgb, wordAlpha);
                int outline = withAlpha(COLOR_OUTLINE_BASE, wordAlpha * 0.90f);

                poseStack.pushPose();
                poseStack.translate(wordCenterX, rowY + bounceY, 0f);
                poseStack.scale(wordScale, wordScale, 1f);

                FormattedCharSequence seq = Component.literal(wr.text()).getVisualOrderText();
                collector.submitText(
                        poseStack,
                        -wr.widthPx() * 0.5f,
                        0f,
                        seq,
                        false,
                        displayMode,
                        LightCoordsUtil.FULL_BRIGHT,
                        color,
                        0,
                        outline
                );
                poseStack.popPose();
            }
        }
    }

    private List<WrappedRow> layoutWrappedWords(Font font, List<LyricLine.WordSlice> words) {
        List<WrappedRow> rows = new ArrayList<>();
        int spaceW = Math.max(2, font.width(" "));

        List<WordRender> currentRowWords = new ArrayList<>();
        int currentWidth = 0;

        for (LyricLine.WordSlice slice : words) {
            int w = font.width(slice.word());
            int needed = currentRowWords.isEmpty() ? w : (currentWidth + spaceW + w);
            if (!currentRowWords.isEmpty() && needed > MAX_LINE_WIDTH_PX) {
                rows.add(new WrappedRow(currentRowWords, currentWidth));
                currentRowWords = new ArrayList<>();
                currentWidth = 0;
            }
            int xOff = currentRowWords.isEmpty() ? 0 : (currentWidth + spaceW);
            currentRowWords.add(new WordRender(slice.word(), xOff, w, slice.startFraction(), slice.endFraction()));
            currentWidth = xOff + w;
        }
        if (!currentRowWords.isEmpty()) {
            rows.add(new WrappedRow(currentRowWords, currentWidth));
        }
        return rows;
    }

    private void submitWrappedPlain(SubmitNodeCollector collector, Font font, PoseStack poseStack,
                                    String text, int color, int outlineColor, Font.DisplayMode displayMode) {
        List<String> rows = wrapText(font, text);
        float startY = -((rows.size() - 1) * LINE_SPACING_PX) * 0.5f;
        for (int i = 0; i < rows.size(); i++) {
            submitCenteredOutlined(
                    collector, font, poseStack,
                    rows.get(i),
                    0f, startY + i * LINE_SPACING_PX,
                    color, outlineColor, displayMode
            );
        }
    }

    private void submitCenteredOutlined(SubmitNodeCollector collector, Font font, PoseStack poseStack,
                                        String text, float centerX, float y,
                                        int color, int outlineColor, Font.DisplayMode displayMode) {
        if (text == null || text.isBlank()) return;
        FormattedCharSequence seq = Component.literal(text).getVisualOrderText();
        float x = centerX - font.width(seq) * 0.5f;
        collector.submitText(
                poseStack,
                x, y,
                seq,
                false,
                displayMode,
                LightCoordsUtil.FULL_BRIGHT,
                color,
                0,
                outlineColor
        );
    }

    private List<String> wrapText(Font font, String text) {
        List<String> rows = new ArrayList<>();
        if (text == null || text.isBlank()) return rows;

        StringBuilder current = new StringBuilder();
        for (String word : text.trim().split("\\s+")) {
            if (current.isEmpty()) {
                current.append(word);
            } else if (font.width(current + " " + word) <= MAX_LINE_WIDTH_PX) {
                current.append(' ').append(word);
            } else {
                rows.add(current.toString());
                current = new StringBuilder(word);
            }
        }
        if (!current.isEmpty()) {
            rows.add(current.toString());
        }
        return rows;
    }

    private static long estimateLineDurationMs(LyricLine current, LyricLine next) {
        long start = current.startMs();
        if (next != null && next.startMs() > start) {
            return Math.min(next.startMs() - start, 8000L);
        }
        return Mth.clamp(current.words().size() * 480L, 1800L, 6500L);
    }

    private static float easeOutCubic(float t) {
        float x = Mth.clamp(t, 0f, 1f);
        float inv = 1f - x;
        return 1f - inv * inv * inv;
    }

    private static int withAlpha(int rgb, float alpha01) {
        int a = Mth.clamp((int) (alpha01 * 255f), 0, 255);
        return (a << 24) | (rgb & 0x00FFFFFF);
    }

    private static int lerpRgb(int c1, int c2, float t) {
        float k = Mth.clamp(t, 0f, 1f);
        int r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        int r2 = (c2 >> 16) & 0xFF, g2 = (c2 >> 8) & 0xFF, b2 = c2 & 0xFF;
        int r = (int) Mth.lerp(k, r1, r2);
        int g = (int) Mth.lerp(k, g1, g2);
        int b = (int) Mth.lerp(k, b1, b2);
        return (r << 16) | (g << 8) | b;
    }
}

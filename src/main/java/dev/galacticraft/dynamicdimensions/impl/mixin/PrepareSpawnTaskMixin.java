/*
 * Copyright (c) 2021-2026 Team Galacticraft
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package dev.galacticraft.dynamicdimensions.impl.mixin;

import dev.galacticraft.dynamicdimensions.impl.Constants;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.TimeUnit;

/**
 * A joining player's spawn level is chosen when {@code PrepareSpawnTask} starts, during the configuration phase, and
 * used up to a client round trip later. If that level is a dynamic dimension removed in the meantime, vanilla would load
 * chunks in, and finally block the server thread waiting for entities of, a closed level. Choose a new spawn instead:
 * the world spawn, found the way vanilla finds the spawn of a new player. Coordinates saved for the removed level mean
 * nothing in another level, so the search starts at the world spawn position only if the world spawn is in the level
 * the player now spawns in, and at {@code (0, sea level, 0)} otherwise.
 */
@Mixin(PrepareSpawnTask.class)
public abstract class PrepareSpawnTaskMixin {
    /** Upper bound on finishing a spawn search that was restarted after the configuration phase (see below). */
    @Unique
    private static final long RESTARTED_SPAWN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);

    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    public abstract void close();

    @Shadow
    public abstract boolean tick();

    @Unique
    private void dynamicdimensions$restartIfSpawnLevelRemoved() {
        ServerLevel level = switch (((PrepareSpawnTask) (Object) this).state) {
            case null -> null;
            case PrepareSpawnTask.Preparing preparing -> preparing.spawnLevel;
            case PrepareSpawnTask.Ready ready -> ready.spawnLevel;
        };
        if (level == null || this.server.getLevel(level.dimension()) == level) return;
        Constants.LOGGER.warn("Spawn level {} of a joining player was removed while they were connecting; spawning them at the world spawn", level.dimension().identifier());
        this.close();
        // same fallback as vanilla's start() for a player without a saved level
        LevelData.RespawnData respawnData = this.server.getWorldData().overworldData().getRespawnData();
        ServerLevel respawnLevel = this.server.getLevel(respawnData.dimension());
        ServerLevel spawnLevel = respawnLevel != null ? respawnLevel : this.server.overworld();
        BlockPos suggestion = spawnLevel.dimension().equals(respawnData.dimension())
                ? respawnData.pos()
                : new BlockPos(0, spawnLevel.getSeaLevel(), 0);
        PrepareSpawnTask self = (PrepareSpawnTask) (Object) this;
        self.state = self.new Preparing(spawnLevel, PlayerSpawnFinder.findSpawn(spawnLevel, suggestion), new Vec2(respawnData.yaw(), respawnData.pitch()));
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void restartOnTick(CallbackInfoReturnable<Boolean> cir) {
        this.dynamicdimensions$restartIfSpawnLevelRemoved();
    }

    @Inject(method = "keepAlive", at = @At("HEAD"))
    private void restartOnKeepAlive(CallbackInfo ci) {
        this.dynamicdimensions$restartIfSpawnLevelRemoved();
    }

    /**
     * The task has already completed when the player is spawned, so a restarted spawn selection is finished here,
     * driving chunk loading the same way vanilla's {@code waitForEntities} does, for at most
     * {@link #RESTARTED_SPAWN_TIMEOUT_NANOS}. If the search does not finish in time the player is disconnected
     * (vanilla's {@code handleConfigurationFinished} turns the exception into a disconnect) rather than stalling the
     * server.
     */
    @Inject(method = "spawnPlayer", at = @At("HEAD"))
    private void restartOnSpawn(Connection connection, CommonListenerCookie cookie, CallbackInfoReturnable<ServerPlayer> cir) {
        this.dynamicdimensions$restartIfSpawnLevelRemoved();
        if (!(((PrepareSpawnTask) (Object) this).state instanceof PrepareSpawnTask.Ready)) {
            long deadline = Util.getNanos() + RESTARTED_SPAWN_TIMEOUT_NANOS;
            this.server.managedBlock(() -> this.tick() || Util.getNanos() >= deadline);
            if (!(((PrepareSpawnTask) (Object) this).state instanceof PrepareSpawnTask.Ready)) {
                this.close();
                throw new IllegalStateException("Dynamic Dimensions: no spawn position was found within "
                        + TimeUnit.NANOSECONDS.toSeconds(RESTARTED_SPAWN_TIMEOUT_NANOS) + " s after the spawn level of a joining player was removed");
            }
        }
    }
}

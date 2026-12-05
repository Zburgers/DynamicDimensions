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
package dev.galacticraft.dynamicdimensions.impl.gametest.mixin;

import dev.galacticraft.dynamicdimensions.impl.gametest.TestHooks;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Test fault injection for {@link TestHooks.SavedDataGate}: holds back or fails the saved data writes of one storage
 * (vanilla only logs a failed write).
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageTestMixin {
    @Inject(method = "tryWrite", at = @At("HEAD"))
    private void holdWrite(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        TestHooks.SavedDataGate gate = TestHooks.savedDataGates.get(this);
        if (gate == null) return;
        gate.entered.countDown();
        try {
            gate.release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Inject(method = "tryWrite", at = @At(value = "INVOKE", target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V"))
    private void failWrite(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) throws IOException {
        TestHooks.SavedDataGate gate = TestHooks.savedDataGates.get(this);
        if (gate != null && gate.fail) {
            throw new IOException("deliberate test saved data write failure of " + type.id());
        }
    }

    @Inject(method = "tryWrite", at = @At(value = "INVOKE", target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V", shift = At.Shift.AFTER))
    private void recordWrite(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        TestHooks.SavedDataGate gate = TestHooks.savedDataGates.get(this);
        if (gate != null) gate.completed = true;
    }
}

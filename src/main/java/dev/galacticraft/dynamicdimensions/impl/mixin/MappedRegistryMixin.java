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

import dev.galacticraft.dynamicdimensions.impl.accessor.HolderIdSnapshot;
import dev.galacticraft.dynamicdimensions.impl.registry.SnapshotHolderIdMap;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.WritableRegistry;
import net.minecraft.resources.ResourceKey;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Lets the dimension type registry encode holders (the login, respawn and tag packets, written on network threads)
 * from an immutable snapshot, so rebinding a retired entry on the server thread cannot race the encoder.
 */
@Mixin(MappedRegistry.class)
public abstract class MappedRegistryMixin<T> implements WritableRegistry<T>, HolderIdSnapshot {
    @Shadow
    @Final
    private ObjectList<Holder.Reference<T>> byId;

    @Unique
    private boolean dynamicdimensions$snapshotEnabled;
    @Unique
    private volatile @Nullable Map<Holder<T>, Integer> dynamicdimensions$holderIds;

    @Override
    public @NotNull IdMap<Holder<T>> asHolderIdMap() {
        return new SnapshotHolderIdMap<>(this, () -> this.dynamicdimensions$holderIds);
    }

    @Override
    public void dynamicdimensions$enableHolderIdSnapshot() {
        this.dynamicdimensions$snapshotEnabled = true;
        this.dynamicdimensions$refreshHolderIds();
    }

    @Override
    public void dynamicdimensions$refreshHolderIds() {
        if (!this.dynamicdimensions$snapshotEnabled) return;
        Map<Holder<T>, Integer> ids = new IdentityHashMap<>(this.byId.size() * 2);
        for (int i = 0; i < this.byId.size(); i++) ids.put(this.byId.get(i), i);
        this.dynamicdimensions$holderIds = Collections.unmodifiableMap(ids);
    }

    @Inject(method = "register", at = @At("RETURN"))
    private void dynamicdimensions$refreshAfterRegister(ResourceKey<T> key, T value, RegistrationInfo info, CallbackInfoReturnable<Holder.Reference<T>> cir) {
        this.dynamicdimensions$refreshHolderIds();
    }
}

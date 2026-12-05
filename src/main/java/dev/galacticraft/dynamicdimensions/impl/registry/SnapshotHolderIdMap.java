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
package dev.galacticraft.dynamicdimensions.impl.registry;

import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The {@link Registry#asHolderIdMap()} of a registry, answering {@link #getId} for registered holders from an
 * immutable identity snapshot when one is available. A holder keeps its raw id when its value is rebound, so the
 * snapshot stays valid until an entry is registered or unregistered, and readers never touch the registry's
 * value to id map (a non-thread-safe hash map the server thread mutates while rebinding). Without a snapshot this
 * behaves exactly like the vanilla default.
 */
@ApiStatus.Internal
public final class SnapshotHolderIdMap<T> implements IdMap<Holder<T>> {
    private final Registry<T> registry;
    private final Supplier<@Nullable Map<Holder<T>, Integer>> snapshot;

    public SnapshotHolderIdMap(@NotNull Registry<T> registry, @NotNull Supplier<@Nullable Map<Holder<T>, Integer>> snapshot) {
        this.registry = registry;
        this.snapshot = snapshot;
    }

    @Override
    public int getId(Holder<T> thing) {
        Map<Holder<T>, Integer> ids = this.snapshot.get();
        if (ids != null) {
            Integer id = ids.get(thing);
            if (id != null) return id;
        }
        return this.registry.getId(thing.value());
    }

    @Override
    @SuppressWarnings("unchecked")
    public @Nullable Holder<T> byId(int id) {
        return (Holder<T>) this.registry.get(id).orElse(null);
    }

    @Override
    public int size() {
        return this.registry.size();
    }

    @Override
    @SuppressWarnings("unchecked")
    public @NotNull Iterator<Holder<T>> iterator() {
        return this.registry.listElements().map(e -> (Holder<T>) e).iterator();
    }
}

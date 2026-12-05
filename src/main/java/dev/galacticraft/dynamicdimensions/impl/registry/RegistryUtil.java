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

import com.mojang.serialization.Lifecycle;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.accessor.HolderIdSnapshot;
import dev.galacticraft.dynamicdimensions.impl.mixin.MappedRegistryAccessor;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.core.DefaultedMappedRegistry;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentLookup;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Low-level helpers for adding and removing entries from (frozen) vanilla registries at runtime.
 *
 * <p>26.2 note: {@code MappedRegistry#freeze()} now refuses to run once tags have been bound, so a frozen
 * registry is re-frozen by restoring the {@code frozen} flag and binding the new holder's value/tags directly
 * (the same work {@code freeze()} would have done for that one holder).</p>
 */
@ApiStatus.Internal
public final class RegistryUtil {
    private RegistryUtil() {}

    @SuppressWarnings("unchecked")
    public static <T> void unregister(@NotNull Registry<T> registry, @NotNull Identifier id) {
        if (!registry.containsKey(id)) {
            Constants.LOGGER.warn("Tried to remove non-existent key {}", id);
            return;
        }
        if (!(registry instanceof MappedRegistry<T>)) {
            throw new IllegalStateException("Dynamic Dimensions: Non-vanilla '" + registry.key().identifier() + "' registry! " + registry.getClass().getName());
        }
        if (registry instanceof DefaultedRegistry<?> reg && reg.getDefaultKey().equals(id)) {
            throw new IllegalArgumentException("Cannot remove default value in registry!");
        }

        MappedRegistryAccessor<T> accessor = (MappedRegistryAccessor<T>) registry;
        ResourceKey<T> key = ResourceKey.create(registry.key(), id);
        Holder.Reference<T> holder = accessor.getByLocation().get(id);
        T value = holder.value();

        ObjectList<Holder.Reference<T>> byId = accessor.getById();
        int rawId = accessor.getToId().removeInt(value);
        if (rawId < 0 || rawId >= byId.size() || byId.get(rawId) != holder) {
            // fall back to an identity search so we never remove the wrong holder
            Constants.LOGGER.warn("ID mismatch in registry '{}' while removing {}", registry.key(), id);
            rawId = -1;
            for (int i = 0; i < byId.size(); i++) {
                if (byId.get(i) == holder) {
                    rawId = i;
                    break;
                }
            }
        }
        if (rawId >= 0) {
            byId.remove(rawId);
            final int removedId = rawId;
            accessor.getToId().replaceAll((t, i) -> i > removedId ? i - 1 : i);
        }

        accessor.getByLocation().remove(id);
        accessor.getByKey().remove(key);
        accessor.getByValue().remove(value);
        accessor.getRegistrationInfos().remove(key);
        Lifecycle base = Lifecycle.stable();
        for (RegistrationInfo info : accessor.getRegistrationInfos().values()) {
            base = base.add(info.lifecycle());
        }
        accessor.setRegistryLifecycle(base);

        // strip the removed holder from every bound tag (both the registration-time tags and the live tag set)
        Set<HolderSet.Named<T>> tags = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        tags.addAll(accessor.getFrozenTags().values());
        try {
            registry.getTags().forEach(tags::add);
        } catch (IllegalStateException ignored) {
            // tags not bound yet
        }
        for (HolderSet.Named<T> set : tags) {
            if (!set.isBound()) continue;
            List<Holder<T>> contents = new ArrayList<>(set.size());
            boolean changed = false;
            for (Holder<T> content : set) {
                if (content == holder || content.is(key)) {
                    changed = true;
                } else {
                    contents.add(content);
                }
            }
            if (changed) set.bind(contents);
        }
        // the removed holder itself must not keep answering is(tag) for anyone still holding it
        holder.bindTags(List.of());

        if (accessor.getUnregisteredIntrusiveHolders() != null) {
            accessor.getUnregisteredIntrusiveHolders().remove(value);
        }
        if (accessor.isFrozen()) {
            accessor.setComponentLookup(new DataComponentLookup<>(byId));
        }
        ((HolderIdSnapshot) registry).dynamicdimensions$refreshHolderIds();
    }

    public static <T> Holder.@NotNull Reference<T> registerUnfreeze(@NotNull Registry<T> registry, @NotNull Identifier id, @NotNull T value) {
        Holder.Reference<T> ref = registerUnfreezeExact(registry, id, value);
        MappedRegistryAccessor<T> accessor = (MappedRegistryAccessor<T>) registry;
        assert accessor.getById().get(accessor.getToId().getInt(ref.value())) == ref;
        return ref;
    }

    @SuppressWarnings("unchecked")
    public static <T> Holder.@NotNull Reference<T> registerUnfreezeExact(@NotNull Registry<T> registry, @NotNull Identifier id, @NotNull T value) {
        ResourceKey<T> key = ResourceKey.create(registry.key(), id);
        if (registry.containsKey(id)) {
            Constants.LOGGER.warn("Tried to add pre-existing key {}", id);
            return registry.getOrThrow(key);
        }
        if (registry.getClass() != MappedRegistry.class && registry.getClass() != DefaultedMappedRegistry.class) {
            throw new IllegalStateException("Dynamic Dimensions: Non-vanilla '" + registry.key().identifier() + "' registry! " + registry.getClass().getName());
        }

        MappedRegistry<T> mapped = (MappedRegistry<T>) registry;
        MappedRegistryAccessor<T> accessor = (MappedRegistryAccessor<T>) registry;
        boolean frozen = accessor.isFrozen();
        Holder.Reference<T> ref;
        if (frozen) accessor.setFrozen(false);
        try {
            ref = mapped.register(key, value, RegistrationInfo.BUILT_IN);
        } finally {
            if (frozen) accessor.setFrozen(true);
        }
        if (frozen) {
            // what MappedRegistry#freeze()/refreshTagsInHolders would have done for this holder
            ref.bindValue(value);
            ref.bindTags(List.of());
            accessor.setComponentLookup(new DataComponentLookup<>(accessor.getById()));
        }
        return ref;
    }
}

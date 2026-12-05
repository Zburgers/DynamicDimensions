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
package dev.galacticraft.dynamicdimensions.impl.network;

import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import dev.galacticraft.dynamicdimensions.impl.mixin.MappedRegistryAccessor;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.dimension.DimensionType;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client-side mirroring of the server's dimension type registry (pure registry operations, so they can be tested on
 * a server).
 */
@ApiStatus.Internal
public final class DimensionTypeMirror {
    private DimensionTypeMirror() {}

    /**
     * Registers {@code type} under {@code id}, or, if {@code id} is already registered (a retired dimension type taken
     * over by a new dimension, or a repeated payload), replaces its value in place, keeping its raw id.
     */
    public static void applyCreate(@NotNull Registry<DimensionType> registry, @NotNull Identifier id, @NotNull DimensionType type) {
        if (registry.containsKey(id)) {
            rebind(registry, id, type);
            return;
        }
        RegistryUtil.registerUnfreezeExact(registry, id, type);
    }

    /**
     * Replaces the value of the registered entry {@code id} with {@code type}, keeping its holder, raw id and tags.
     *
     * @throws IllegalStateException if {@code id} is not registered or {@code type} is registered under another id
     */
    @SuppressWarnings("unchecked")
    public static void rebind(@NotNull Registry<DimensionType> registry, @NotNull Identifier id, @NotNull DimensionType type) {
        MappedRegistryAccessor<DimensionType> accessor = (MappedRegistryAccessor<DimensionType>) registry;
        Holder.Reference<DimensionType> holder = accessor.getByLocation().get(id);
        if (holder == null) throw new IllegalStateException("Dimension type " + id + " is not registered");
        DimensionType old = holder.value();
        if (old == type) return;
        Holder.Reference<DimensionType> owner = accessor.getByValue().get(type);
        if (owner != null) {
            throw new IllegalStateException("This DimensionType instance is already registered as " + owner.key().identifier());
        }
        // The holder keeps its raw id. Network threads encode holders from the registry's holder id snapshot (see
        // SnapshotHolderIdMap), not from these maps; still, the new value is added before the old one is removed, so a
        // value lookup never sees the entry missing.
        int rawId = accessor.getToId().getInt(old);
        accessor.getToId().put(type, rawId);
        accessor.getByValue().put(type, holder);
        holder.bindValue(type);
        accessor.getToId().removeInt(old);
        accessor.getByValue().remove(old);
    }

    /**
     * Makes {@code registry} list exactly the ids in {@code order}, in that order (raw id = index), with the
     * definitions in {@code types}.
     * Entries are removed from the end down to the first index that differs, then the server's entries from that
     * index on are registered again from {@code types}. Only entries the server owns a definition for (in
     * {@code types}) or that no longer exist on the server may be removed. Entries before that index that the server
     * sent a definition for are rebound to it (the server may have replaced the definition of a retired type while
     * the client was configuring).
     *
     * @throws IllegalStateException if the registries cannot be reconciled (the caller disconnects)
     */
    public static void applySync(@NotNull Registry<DimensionType> registry, @NotNull List<Identifier> order, @NotNull Map<Identifier, DimensionType> types) {
        List<Identifier> current = ids(registry);
        int first = 0;
        while (first < current.size() && first < order.size() && current.get(first).equals(order.get(first))) first++;
        boolean tailMatches = first == current.size() && first == order.size();
        if (tailMatches) {
            rebindPrefix(registry, order, types, first);
            return;
        }

        Set<Identifier> serverIds = new HashSet<>(order);
        for (int i = first; i < current.size(); i++) {
            Identifier id = current.get(i);
            if (serverIds.contains(id) && !types.containsKey(id)) {
                throw new IllegalStateException("Cannot reconcile dimension types: " + id + " moved from raw id " + i + " to " + order.indexOf(id) + " and its definition was not sent");
            }
        }
        for (int i = first; i < order.size(); i++) {
            Identifier id = order.get(i);
            if (!types.containsKey(id)) {
                throw new IllegalStateException("Cannot reconcile dimension types: no definition for " + id + " at raw id " + i);
            }
        }

        rebindPrefix(registry, order, types, first);
        for (int i = current.size() - 1; i >= first; i--) {
            RegistryUtil.unregister(registry, current.get(i));
        }
        for (int i = first; i < order.size(); i++) {
            RegistryUtil.registerUnfreezeExact(registry, order.get(i), types.get(order.get(i)));
        }

        List<Identifier> result = ids(registry);
        if (!result.equals(order)) {
            throw new IllegalStateException("Dimension type sync failed: expected " + order + " but got " + result);
        }
        Constants.LOGGER.debug("Reconciled dimension types from raw id {}: {}", first, order.subList(first, order.size()));
    }

    private static void rebindPrefix(Registry<DimensionType> registry, List<Identifier> order, Map<Identifier, DimensionType> types, int end) {
        for (int i = 0; i < end; i++) {
            DimensionType type = types.get(order.get(i));
            if (type != null) rebind(registry, order.get(i), type);
        }
    }

    public static @NotNull List<Identifier> ids(@NotNull Registry<DimensionType> registry) {
        List<Identifier> ids = new ArrayList<>(registry.size());
        for (int i = 0; i < registry.size(); i++) {
            DimensionType type = registry.byId(i);
            Identifier id = type == null ? null : registry.getKey(type);
            if (id == null) throw new IllegalStateException("Dimension type registry has a hole at raw id " + i);
            ids.add(id);
        }
        return ids;
    }
}

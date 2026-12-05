# DynamicDimensions: port to Minecraft 26.2 (Fabric)

Branch `fabric-26.2`, ported from upstream `minecraft/1.21` (`cb83d22`, version `0.10.0`, Minecraft 1.21.1,
common/fabric/neoforge). The result is **Fabric only**, for Minecraft 26.2.

| | |
|---|---|
| Maven coordinates | `dev.galacticraft:dynamicdimensions-fabric:0.10.0+26.2` (same artifact id as upstream's Fabric artifact) |
| Mod id | `dynamicdimensions` (unchanged) |
| Packages | `dev.galacticraft.dynamicdimensions.api.*` (unchanged) |
| Minecraft | 26.2 |
| Fabric Loader | 0.19.3 |
| Fabric API | 0.156.0+26.2 |
| Loom | `net.fabricmc.fabric-loom` 1.17.20, non-remapping (Mojang names, no mappings layer) |
| Gradle | wrapper 9.5.1 |
| Java | 25 |

## Build layout: single module

Upstream had three Gradle projects (`common`, `fabric`, `neoforge`). NeoForge is out of scope, and with only one
loader left, `common` would just be an extra project that `fabric` re-includes. The port therefore **collapses everything
into a single Loom project**:

- `src/main`: API, server logic, mixins, Fabric entrypoint and config. This is the old `common` + `fabric` main.
- `src/client`: client-only code. These are the payload receivers and the client entrypoint. Loom's
  `splitEnvironmentSourceSets()` enforces that the server never references client classes. The lang file also lives
  here, because only the client renders the actionbar message.
- `src/gametest`: server and client GameTests in a separate test mod (`dynamicdimensions-test`). It is not part of the
  published jar.

The `PlatformHelper` service indirection (`impl.platform`) is kept with its single Fabric implementation. This keeps
the code shape close to upstream and makes future merges easier. The Groovy build (`build.gradle`) replaces the Kotlin
DSL multi-project scripts.

## Feature map

| Feature | How it was ported | Tested by |
|---|---|---|
| `DynamicDimensionRegistry.from(server)` | `MinecraftServerMixin` creates the registry in `<init>` and exposes it through `DynamicDimensionProvider` | every test |
| `createDynamicDimension` (deletes old data) | New `LevelStem` + `DimensionType` entries are registered at runtime (`RegistryUtil.registerUnfreeze`, rewritten for 26.2's `MappedRegistry`). The level is built like vanilla's non-overworld branch of `createLevels`: `DerivedLevelData`, saved tickets re-activated, world border listener, spawn flags. | `createPopulateAndDeleteDimension`, `recreateDynamicDimension`, all client scenarios |
| `loadDynamicDimension` (keeps data) | Same as create, but the level directory is not deleted | `reloadDynamicDimension`, `commandsManageDimensions`, client restart scenario |
| `unloadDynamicDimension` | Players are evacuated; then the chunk system is flushed like vanilla `stopServer` (deactivate tickets, tick, drain the chunk-source mailbox, bounded to 10 s); then save, close, and remove from `levels`, `LEVEL_STEM` and `DIMENSION_TYPE`; then clients are notified | `unloadDynamicDimension`, `reloadDynamicDimension` |
| `deleteDynamicDimension` | Unload, then delete the dimension directory | `createPopulateAndDeleteDimension`, `removedDimensionsDelete`, client scenarios |
| Deferred add/remove while levels tick | Work is queued and applied at the `tickChildren` HEAD, so the level map is never modified during iteration | create/delete during GameTests (run inside the level tick) |
| `PlayerRemover` / `PlayerRemover.DEFAULT` | `DEFAULT` sends the "Dimension … was removed." actionbar message and uses vanilla respawn resolution. If that falls back, it uses the world spawn, then the overworld spawn. | `playersAreEvacuatedOnDelete` (FakePlayer); client scenarios (real player, singleplayer and dedicated; the screenshots show the message) |
| Registry consistency after removal | Raw ids are re-packed, holders unbound, and removed entries stripped from tags | `registryStaysConsistentAfterMiddleRemoval`; every client step compares the client and server `DIMENSION_TYPE` registries id-for-id |
| Client sync: dimension created while connected | Fabric play payload `dynamicdimensions:create_dimension`, with the type encoded using vanilla `DimensionType.NETWORK_CODEC` and registry ops | client singleplayer and dedicated scenarios |
| Client sync: dimension removed while connected | Payload `dynamicdimensions:remove_dimension` | client singleplayer and dedicated scenarios |
| Client sync: joining after a dimension exists | Vanilla configuration-phase registry sync (the dimension type is in the server's synced registry) | dedicated scenario, `client_ds_early` (created before `connect()`) |
| `DynamicDimensionLoadCallback` (consumers re-create dimensions on start) | Invoked at `MinecraftServer.prepareLevels` RETURN | client restart scenario: log out inside the dimension, reopen the world, and the player is back inside with the blocks intact |
| Not persisting the dimension list (upstream contract; see README) | 26.2 writes world-gen settings from the snapshot loaded at startup, so runtime stems never reach `level.dat`. Upstream's `PrimaryLevelDataMixin` is no longer needed. | client restart scenario, third start without the callback: the dimension is gone and the player is placed in the overworld |
| `DimensionAddedCallback` / `DimensionRemovedCallback` | Same events, also bridged to Fabric `ServerLevelEvents.LOAD/UNLOAD` | invoked on every create/remove |
| `DynamicDimensionProperties` | Stored, retrieved and cleared per level (see deviations) | n/a (plain storage) |
| `/dynamicdimension` and `/dyndim` (`create`, `load`, `unload`, `delete`; optional generator and type NBT) | Brigadier with the 26.2 permission API (`Commands.hasPermission(PermissionCheck.Require(...))`). Off by default, as upstream (`config/dynamic_dimensions.json`). | `commandsManageDimensions`, which covers both forms, failure cases, and that unload keeps files while delete removes them |
| Invalid requests refused | Overworld/vanilla ids, ids that are already registered or pending, and reused `DimensionType` instances all return `null`/`false` | `invalidRequestsAreRefused` |

### Mixins (re-derived from the 26.2 sources)

`dynamicdimensions.mixins.json` (`required: true`, `defaultRequire: 1`):

- `MinecraftServerMixin`: `<init>` RETURN, `prepareLevels` RETURN, and `tickChildren` HEAD ×2 / RETURN.
- `MinecraftServerAccessor`: `storageSource`, `executor`.
- `MappedRegistryAccessor`: `frozenTags`, `unregisteredIntrusiveHolders`, `byId`, `toId`, `byLocation`, `byKey`,
  `byValue`, `registrationInfos`, `frozen`, `registryLifecycle`, `componentLookup`.

The access widener opens `Holder.Reference#bindValue/bindTags` and `HolderSet.Named#bind`.

All runs (GameTest, client GameTest, server) use `-Dmixin.debug.verify=true -Dmixin.debug.countInjections=true`.
No injection fails or applies zero times. The logs contain no `InjectionError` or count mismatch.

Removed because their targets are gone or no longer needed in 26.2:

- `PrimaryLevelDataMixin`, `PrimaryLevelDataAccessor`
- `ChunkMapAccessor`, `DistanceManagerAccessor`, `ServerChunkCacheAccessor` (the view distance now comes from the
  `PlayerList` in the `ServerChunkCache` constructor)
- `HolderSetNamedAccessor` (replaced by the access widener)
- `ReloadableServerResourcesAccessor`
- the Sable compat mixins

## API changes for consumers

1. **`ResourceLocation` → `Identifier`** in every API signature. Vanilla renamed the class; there is no other
   signature change.
   - Affected: `DynamicDimensionRegistry` (all `id` parameters) and `DynamicDimensionLoadCallback.DynamicDimensionLoader`.
   - Package names, class names, method names, parameter order and return types are unchanged.
2. **`PlayerRemover.DEFAULT` behaviour.** It still sends the "removed" actionbar message and teleports the player out.
   The destination is now resolved through vanilla `findRespawnPositionAndUseSpawnBlock(false, …)`, so a bed or anchor
   respawn point works like vanilla and anchor charge is not consumed. If that point is inside the removed dimension
   or missing, the player goes to the world spawn, and finally the overworld spawn. Upstream used
   `getRespawnPosition` with no bed or anchor validation.
3. **Networking uses Fabric payloads instead of BadPackets.**
   - The payloads are `dynamicdimensions:create_dimension` and `dynamicdimensions:remove_dimension`.
   - The `S2CPackets.CreateDimension` record component was renamed to `dimensionType`.
   - The type is encoded with `DimensionType.NETWORK_CODEC`.
   - This is internal (`impl`) and only matters to mods that send these packets themselves.
   - BadPackets is no longer a dependency.
4. **The Sable physics compat is removed.** There is no 26.2 Sable. `DynamicDimensionProperties` are still stored and
   returned by `get/set/clearDimensionProperties`, but this library does not act on them.
5. **On a singleplayer or LAN host, the client receiver no longer registers or unregisters the dimension type.**
   - The integrated-server client shares the server's registry instances (`handleConfigurationFinished`), so the server
     has already done it.
   - Remote clients and LAN guests still mirror the change.
   - This is visible only if you inspect the client registry from a payload handler.
6. **Commands.**
   - Permission is checked through the 26.2 permission API, still using `command_permission_level` from the config.
   - `enable_commands` is now read when the command dispatcher is built rather than only at mod init. A change made
     through the config takes effect on the next server start or reload.
   - The default is unchanged: off.
7. **The unload flush is bounded.** A dimension whose chunk system still has work after 10 s is saved anyway, with a
   warning, instead of risking a hang.
8. **The lang file moved to client resources** (`assets/dynamicdimensions/lang/en_us.json`). The keys are unchanged.
9. **Added internal helpers**, not API: `DynamicDimensionRegistryImpl#dynamicDimensions()` and
   `DynamicDimensionsCommands.copyOverworldType(RegistryAccess)`.
10. **Artifact and POM.**
    - One artifact, `dynamicdimensions-fabric`. There are no longer `-common` or `-neoforge` artifacts.
    - Loom is non-remapping, so consumers use `implementation`, not `modImplementation`.
    - The POM declares `fabric-api-base`, `fabric-command-api-v2`, `fabric-lifecycle-events-v1` and
      `fabric-networking-api-v1` (compile), plus full `fabric-api` 0.156.0+26.2 (runtime).

The `DimensionType` reuse rule is not new: a type *instance* that is already registered under another id is rejected
with an ERROR log and `null`. Pass a fresh instance.

## Deviations from upstream

- Fabric only; NeoForge has been removed. The project is a single module (see above).
- Sable compat has been dropped (point 4 above).
- `PrimaryLevelDataMixin` was removed. Its job, keeping dynamic stems out of `level.dat`, is already done by vanilla in
  26.2. The restart test shows that stems do not come back without the callback.
- The unload procedure was rewritten to follow 26.2's `stopServer`: ticket deactivation, the
  `ServerChunkCache#pollTask` drain, and `chunkMap.hasWork()`. The old accessor-based distance-manager purge has no
  equivalent in 26.2.
- Upstream's GameTests (`Assertions`, NeoForge structure files) were replaced. There is a new server suite (10 tests)
  and a new client GameTest suite that uses Fabric's GameTest APIs.
- The CI workflows were updated for a single module and Java 25. The `spotlessCheck` step was dropped because the
  single-module build has no Spotless. License headers were kept by hand.

## Tests

### Server GameTests (`src/gametest/.../DynamicDimensionsGametest.java`): 10/10 pass

| Test | Proves |
|---|---|
| `createPopulateAndDeleteDimension` | Runtime creation; the flat generator output is correct; blocks are placed; a pig is teleported in and lives in the new level; delete removes the level, its registry entries and its files, and leaves the registries consistent |
| `playersAreEvacuatedOnDelete` | A player (FakePlayer) inside a deleted dimension is moved alive to the overworld and is tracked there |
| `unloadDynamicDimension` | Unload drops the level and its registry entries but keeps the files |
| `reloadDynamicDimension` | Unload then load restores the placed blocks from disk |
| `recreateDynamicDimension` | Create on an existing id wipes the old data |
| `removedDimensionsDelete` | Delete removes the directory |
| `registryStaysConsistentAfterMiddleRemoval` | Removing a middle entry re-packs raw ids; ids, keys, holders and tags stay consistent |
| `invalidRequestsAreRefused` | Vanilla ids cannot be created, deleted or unloaded; a duplicate id or a reused type instance is refused |
| `commandsManageDimensions` | `/dynamicdimension` and `/dyndim`: create (plain and with NBT; the generator and type are decoded correctly), the duplicate and overworld failures, unload keeps files, delete removes files, load restores blocks |

### Client GameTests (`src/gametest/.../client/DynamicDimensionsClientGametest.java`): pass, headless (`xvfb-run`)

1. **Singleplayer.**
   - Joins a new world.
   - Creates `client_sp` while connected; the client learns it through the create payload.
   - Builds a wall and teleports the player in. The client is in the dimension, uses the synced type, and renders it
     (screenshot).
   - Deletes the dimension with the player inside. The player is back in the overworld, still connected, and both
     sides have forgotten the type and level (screenshot).
   - The client and server registries match id-for-id after each step.
2. **Singleplayer restart (consumer flow).**
   - A `DynamicDimensionLoadCallback` creates `client_restart` at startup. The client knows it at join.
   - Blocks are built, the player enters, and the world is closed.
   - Reopening the world puts the player back inside the dimension, with the blocks intact and rendered (screenshot).
   - Reopening again without the callback puts the player in the overworld, and the dimension is unknown (screenshot).
3. **Dedicated server (a real network connection, so the payload codecs are exercised).**
   - `client_ds_early` is created before `connect()` and arrives through configuration-phase registry sync.
   - `client_ds` is created while connected; the player enters (screenshot), it is deleted, and the player lands in
     the overworld (screenshot).
   - The player then enters and deletes `client_ds_early`, a dimension whose raw id sits after a removed entry.

Screenshots (kept in `docs/screenshots/`, all inspected):

| File | Shows |
|---|---|
| `dynamicdimensions-singleplayer-inside-dimension.png` | The coloured block wall and glowstone on the flat dynamic dimension |
| `dynamicdimensions-singleplayer-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_sp was removed." |
| `dynamicdimensions-restart-rejoined-inside-dimension.png` | After reopening the world: the player is back inside `client_restart`, with the wall and glowstone intact |
| `dynamicdimensions-restart-without-callback-overworld.png` | Reopened without the callback: the player is in the overworld, with no crash and no disconnect |
| `dynamicdimensions-dedicated-inside-dimension.png` | The same wall rendered over a real dedicated-server connection (vanilla offline-mode toasts are visible) |
| `dynamicdimensions-dedicated-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_ds was removed." |

## Commands used

```sh
export JAVA_HOME=/home/naki/.local/opt/android-studio/jbr
flock /tmp/mcmods-game.lock ./gradlew clean build --console plain        # compiles, jars, runs server GameTests
flock /tmp/mcmods-game.lock ./gradlew runGameTest --console plain        # server GameTests only
ALSOFT_DRIVERS=null flock /tmp/mcmods-game.lock xvfb-run -a ./gradlew runClientGameTest --console plain
echo eula=true > run/eula.txt
(sleep 150; echo stop) | timeout 300 flock /tmp/mcmods-game.lock ./gradlew runServer --console plain
./gradlew publishToMavenLocal
```

## Known gaps

- `DynamicDimensionProperties` are stored but not applied, because the only consumer was the Sable compat.
- The dimension list is not persisted. This is upstream's documented contract: consumers re-create dimensions through
  `DynamicDimensionLoadCallback`.
- Not tested in a real launcher instance (Prism) or with other mods installed. All in-game testing is in the Loom
  dev runtime with full Fabric API.
- CI client GameTests are not wired up; the workflows run the server GameTests only.

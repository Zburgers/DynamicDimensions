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
- `src/gametest`: server and client GameTests in a separate test mod (`dynamicdimensions-test`, with its own test-only
  mixin config `dynamicdimensions-test.mixins.json`). It is not part of the published jar.

The `PlatformHelper` service indirection (`impl.platform`) is kept with its single Fabric implementation. This keeps
the code shape close to upstream and makes future merges easier. The Groovy build (`build.gradle`) replaces the Kotlin
DSL multi-project scripts.

## Feature map

| Feature | How it was ported | Tested by |
|---|---|---|
| `DynamicDimensionRegistry.from(server)` | `MinecraftServerMixin` creates the registry in `<init>` and exposes it through `DynamicDimensionProvider` | every test |
| `createDynamicDimension` (deletes old data) | The request is validated first (id, storage directory, type instance; see "Storage safety"). New `LevelStem` + `DimensionType` entries are then registered at runtime (`RegistryUtil.registerUnfreeze`, rewritten for 26.2's `MappedRegistry`). The level is built like vanilla's non-overworld branch of `createLevels`: `DerivedLevelData`, saved tickets re-activated, world border listener, spawn flags. If construction throws, the registrations are rolled back (and a level that was built but failed to initialise is closed). If the id belongs to a retired dimension type (see "Registry consistency after removal"), the new type takes over that entry and its raw id. The level is not ticked until the next server tick, like vanilla levels. | `createPopulateAndDeleteDimension`, `recreateDynamicDimension`, `startupLoaderValidatesAndRollsBack`, `registryStaysConsistentAfterMiddleRemoval`, all client scenarios |
| `loadDynamicDimension` (keeps data) | Same as create, but the level directory is not deleted | `reloadDynamicDimension`, `commandsManageDimensions`, client restart scenario |
| `unloadDynamicDimension` | See "Removal procedure" below | `unloadDynamicDimension`, `reloadDynamicDimension` |
| `deleteDynamicDimension` | Unload, then delete exactly the dimension's own directory. The tree is walked twice without following links: first to verify every entry (plain files and directories only, at most 32 levels deep, the same limit validation uses), then to delete. Nothing is deleted if verification fails. | `createPopulateAndDeleteDimension`, `removedDimensionsDelete`, `storageConflictsAreRefused`, `deletionStaysInsideCheckedStorage`, client scenarios |
| Deferred add/remove while levels tick | Work is queued and applied at the single `tickChildren` HEAD hook, so the level map is never modified during iteration. Operations requested from inside an operation (for example from a `DimensionAddedCallback`) are queued and run afterwards, in FIFO order. | create/delete during GameTests (run inside the level tick), `callbacksMayReenterTheRegistry`, client `nestedCreation` |
| Server-thread only | Every mutating API call (including `setDimensionProperties` and `clearDimensionProperties`) and the startup loader throw `IllegalStateException` when called off the server thread | `offThreadCallsAreRejected` |
| `PlayerRemover` / `PlayerRemover.DEFAULT` | `DEFAULT` sends the "Dimension … was removed." actionbar message and uses vanilla respawn resolution (`findRespawnPositionAndUseSpawnBlock(false, …)`). If that resolves into the removed level or the bed/anchor is missing, it uses the world spawn (the overworld if the world spawn is in the removed level), run through vanilla's safe spawn search (`adjustSpawnLocation`). | `playersAreEvacuatedOnDelete`, `evacuationFallsBackForBadRemovers`; client scenarios (real player, singleplayer and dedicated; the screenshots show the message) |
| Registry consistency after removal | Raw ids never shift while the server runs. The dimension type of a removed dimension is **retired**: it stays registered, with its raw id and tags, until the server stops. It is rebound to a copy of its value, so the caller's `DimensionType` instance is released and can be registered again. A retired type does not count as an existing dimension, and a new dimension with the same id takes the entry over. The level stem is still unregistered (stems are not synced to clients). | `registryStaysConsistentAfterMiddleRemoval` (the middle type keeps its raw id, `a`→`c` stays 2 apart, `b`'s instance is reused); client `middleRemovalThenTeleport`, `reloadThenMiddleRemoval`; every client step compares the client and server `DIMENSION_TYPE` registries id-for-id |
| Client sync: dimension created while connected | Fabric play payload `dynamicdimensions:create_dimension`, with the type encoded using vanilla `DimensionType.NETWORK_CODEC` and registry ops. Applied when the payload is **decoded** (see "Network ordering"). A create over a retired id rebinds the client's entry in place. | client singleplayer and dedicated scenarios, `dimensionTypeMirrorReconciles` |
| Client sync: dimension removed while connected | Payload `dynamicdimensions:remove_dimension`; the client drops the level key and keeps its copy of the retired type, so raw ids match the server's | client `middleRemovalThenTeleport` (removes a middle entry and teleports into a later one in the same server task; asserts the later raw id is unchanged) |
| Client sync: joining after a dimension exists | Vanilla configuration-phase registry sync (the dimension type is in the server's synced registry) | dedicated scenario, `client_ds_early` (created before `connect()`) |
| Client sync: changes during configuration/login | `PlayerListMixin` sends `dynamicdimensions:sync_dimensions` (the full ordered type registry plus the current definitions of library-owned types, retired ones included) right before the login packet. The client reconciles both the order and the definitions (`DimensionTypeMirror`; it validates everything before changing anything). From that sync until `placeNewPlayer` RETURN, the window in which Fabric's `JOIN` event runs, the joining player also receives every create/remove payload. A level whose type was registered before the player could receive it is announced again when the level is added, only to players that missed the first payload. | client `changesDuringConfiguration`, `createdOnJoin`, `dimensionTypeMirrorReconciles` |
| Spawn level removed during configuration | `PrepareSpawnTaskMixin` notices that the chosen spawn level is no longer loaded and restarts the spawn search in the world spawn level (vanilla's fallback for a missing dimension). The search starts at the world spawn position if the world spawn is in that level, otherwise at `(0, sea level, 0)`: coordinates saved for the removed level mean nothing elsewhere. A restart at `spawnPlayer` (after the configuration task finished) drives the search for at most 10 s, then disconnects the player instead of stalling the server. `PlayerListMixin` relocates at `placeNewPlayer` HEAD as a backstop. | client `spawnLevelRemoved` during the search (`client_ds_rejoin`, mutation-checked: with the mixin disabled the client test fails with "Timeout loading world") and right before `spawnPlayer` (`client_ds_rejoin_late`, world spawn moved into the removed dimension at 4000/4000: the player lands within 64 blocks of the overworld origin) |
| `DynamicDimensionLoadCallback` (consumers re-create dimensions on start) | Invoked at `MinecraftServer.prepareLevels` RETURN. The startup loader validates before doing any work. A rejected dimension (for example a colliding id) or one that fails to construct (rolled back) is logged and skipped: the loader returns `null`, the dimension's files are kept, and the server keeps starting. | `startupLoaderValidatesAndRollsBack` (a collision is skipped with its files intact, the next load still succeeds); client restart scenario: log out inside the dimension, reopen the world, and the player is back inside with the blocks intact |
| Not persisting the dimension list (upstream contract; see README) | 26.2 writes world-gen settings from the snapshot loaded at startup, so runtime stems never reach `level.dat`. Upstream's `PrimaryLevelDataMixin` is no longer needed. | client restart scenario, third start without the callback: the dimension is gone and the player is placed in the overworld |
| `DimensionAddedCallback` / `DimensionRemovedCallback` | Same events, also bridged to Fabric `ServerLevelEvents.LOAD/UNLOAD`. A throwing listener does not corrupt the registry state. | invoked on every create/remove; `callbacksMayReenterTheRegistry` |
| `DynamicDimensionProperties` | Stored, retrieved and cleared per level. A rejected or failed request never overwrites or clears the properties of the dimension that already owns the id. | `propertiesSurviveRejectedRequests` |
| `/dynamicdimension` and `/dyndim` (`create`, `load`, `unload`, `delete`; optional generator and type NBT) | Brigadier with the 26.2 permission API. **Both roots carry the permission requirement** (a Brigadier redirect does not check its target's requirement). Off by default, as upstream (`config/dynamic_dimensions.json`). | `commandsManageDimensions`, `lowPermissionSourceIsDenied` |
| Invalid requests refused | Overworld/vanilla ids, ids that are already registered or pending, quarantined ids, overlapping storage directories and reused `DimensionType` instances all return `null`/`false` (commands report the reason) | `invalidRequestsAreRefused`, `storageConflictsAreRefused` |

### Storage safety

In 26.2 every level stores its data in `<world>/dimensions/<namespace>/<path>`, and identifier paths may contain `/`.
Ids can therefore nest (`ns:a` and `ns:a/b`), and `ns:a/region` would point into `ns:a`'s region files. Vanilla only
stops paths from escaping `dimensions/`. `impl.storage.DimensionStorage` refuses a create, load or delete when:

- a path segment is empty, `.`, `..`, or one of vanilla's data folder names (`region`, `entities`, `poi`, `data`);
- a namespace or path segment is not a portable file name (vanilla `FileUtil.isPathPartPortable`: a trailing `.`,
  which Windows silently drops, or a reserved device name such as `con`);
- the directory equals, contains, or is inside the directory of any other dimension the server knows (loaded,
  pending, registered as a stem, quarantined, or retired). The check compares normalized paths and the real paths of
  directories that exist. A non-canonical id registered elsewhere still owns its effective path;
- a path component below the real `dimensions` root is a symbolic link, a Windows junction or reparse point, or not a
  directory, or the directory's real path differs from the expected path (any other alias);
- the directory tree contains a link, junction, reparse point or special file, including inside `region`, `entities`,
  `poi` and `data`;
- a parent directory, or anything below the directory (scanned up to 32 levels), already holds another dimension's
  data, or the tree is deeper than 32 levels and cannot be verified.

The resolved world-wide `dimensions` root is the storage boundary, so a world can keep that root on another drive.
The same bounded tree walk validates the directory before creating, loading or deleting a level. Deletion makes a
second pass with the same checks before removing entries. If validation fails, the server logs the reason and keeps
the data.

### Removal procedure

Removal mirrors the per-level part of vanilla `stopServer`. Every step that can fail aborts while the level is intact,
and nothing is unregistered or deleted unless saving and closing are known to have succeeded:

1. **Evacuate.** Run the requested `PlayerRemover`; a throwing remover is logged. Anyone still left is moved with
   `PlayerRemover.DEFAULT`, then by force to the world spawn. If a player still cannot be moved out, the dimension stays
   loaded.
2. **Flush.** Deactivate tickets and flush the chunk system (tick, drain the chunk-source mailbox, run main-thread
   tasks through `managedBlock`), bounded to 10 s. On timeout the tickets are reactivated and the dimension stays loaded.
3. **Save and drain.** Wait for the level's saved-data write chain and its chunk, entity and POI workers, including
   writes scheduled by autosaves. A failed write stays outstanding until that saved-data entry or chunk position is
   written successfully. The guard retries failed data once and aborts while a failure remains or if the drain times
   out. A vanilla save exception also aborts removal.
4. **Callbacks, then re-check.** `DimensionRemovedCallback` (and Fabric `UNLOAD`) fire. If a callback moved a player
   into the dimension, that player is evacuated again with `PlayerRemover.DEFAULT`; if that fails, the dimension stays
   loaded. Drain again so writes scheduled by the callback are covered before closing.
5. **Close.** The level is dropped and closed (closing saves once more). If closing throws, or a write or close failure
   is recorded, the dimension is **quarantined**. Clients drop its level key, and its type, stem and files remain.
   The id cannot be reused until the server restarts.
6. **Unregister.** The level stem is unregistered, the dimension type is retired (see the feature map), clients are
   told, and the files are deleted if requested.

### Network ordering

Vanilla packets reference dimension types by raw registry id. The client decodes packets on the network thread, ahead
of the client thread that handles them. Tag packets (`/reload`, join) carry raw ids fixed when the packet is built.

- **Server: raw ids never shift.** Removing a middle entry would shift every later raw id while packets are in flight.
  Instead, a removed dimension's type is retired and keeps its raw id until the server stops (see the feature map).
  Packet encoders read an immutable holder-to-id snapshot so they can encode the same holder during a type rebind.
- **Join payload budget.** Before registering a type, the server measures the encoded join payload with the proposed
  definition and refuses sizes above 512 KiB. The count includes retired types. Reusing an id keeps the registry slot,
  and the replacement definition must fit.
- **Server.** The create payload is sent before any callback can register something else, so clients see
  registrations in server order.
- **Client.** A decode hook applies a create or sync payload's registry change on the client thread while the network
  thread waits, before the next packet is decoded (a later packet may already use the new raw id). A remove payload
  changes no registry entry. The play-phase handler then only updates the level list. Each payload is applied exactly
  once. If the client thread does not apply the change within
  15 s (system property `dynamicdimensions.clientApplyTimeoutMillis`), the client disconnects with
  "Disconnected: the game could not apply a dimension change from the server within 15.0 seconds. Rejoin to continue."
  (`dynamicdimensions.disconnect.apply_timeout`) instead of decoding later packets against a stale registry.

### Mixins (re-derived from the 26.2 sources)

`dynamicdimensions.mixins.json` (`required: true`, `defaultRequire: 1`):

- `MinecraftServerMixin` initializes the dynamic registry, loads startup levels, applies queued operations at tick
  boundaries and drains queued operations at shutdown.
- `MinecraftServerAccessor`: `storageSource`, `executor`, `levels`.
- `MappedRegistryAccessor`: `frozenTags`, `unregisteredIntrusiveHolders`, `byId`, `toId`, `byLocation`, `byKey`,
  `byValue`, `registrationInfos`, `frozen`, `registryLifecycle`, `componentLookup`.
- `PlayerListMixin`: `placeNewPlayer` HEAD (backstop relocation), before `suspendFlushing` (join-time type sync) and
  RETURN (ends the joining window).
- `PrepareSpawnTaskMixin`: `tick`, `keepAlive` and `spawnPlayer` HEAD (restart the spawn search if the chosen level
  was removed).
- `MappedRegistryMixin` provides the dimension-type holder-to-id snapshot used by packet encoders.
- `IOWorkerMixin` tracks each region write's result and records close failures. A throwing serialization supplier
  completes the write future exceptionally. `ChunkMapMixin` records failures before a chunk reaches the IO queue.
- `SavedDataStorageMixin` exposes the write chain, tracks failed writes by data type and restores dirty flags when
  vanilla cannot serialize a save batch.
- `ServerLevelAccessor`, `PersistentEntitySectionManagerAccessor`, `EntityStorageAccessor`, `ChunkMapAccessor` and
  `SectionStorageAccessor` give the drain access to the workers for that level.

The access widener opens `Holder.Reference#bindValue/bindTags`, `HolderSet.Named#bind`, the `PrepareSpawnTask` state
classes and selected members, and the `IOWorker` pending store and throwing supplier types.

The test mod injects failures into region writes and closes, controls pending saved-data writes, simulates a chunk
system that never becomes idle and hooks the two spawn-restart points.

All runs (GameTest, client GameTest, server) use `-Dmixin.debug.verify=true -Dmixin.debug.countInjections=true`.
No injection fails or applies zero times. The logs contain no `InjectionError` or count mismatch.

Removed because their targets are gone or no longer needed in 26.2:

- `PrimaryLevelDataMixin`, `PrimaryLevelDataAccessor`
- `DistanceManagerAccessor`, `ServerChunkCacheAccessor` (the view distance now comes from the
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
   The destination is resolved through vanilla `findRespawnPositionAndUseSpawnBlock(false, …)`, so a bed or anchor
   respawn point works like vanilla and anchor charge is not consumed. If that point is inside the removed dimension
   or missing, the player goes to the world spawn (the overworld if the world spawn is inside the removed dimension),
   placed by vanilla's safe spawn search. Upstream used `getRespawnPosition` with no bed or anchor validation.
3. **Custom `PlayerRemover`s are checked.** A remover that throws or leaves a player behind no longer leaves the player
   in a closed level: `DEFAULT` and then a forced move to the world spawn follow, and the removal is aborted if anyone
   is still inside.
4. **Threading.** Mutating API calls must be made on the server thread; other threads get an `IllegalStateException`.
   Use `server.execute(...)`. (1.21.1 did not check, and an off-thread call corrupted the level map.)
5. **Startup loader.** The loader passed to `DynamicDimensionLoadCallback` validates before registering anything. For
   an id it rejects (vanilla id, duplicate or colliding id, storage conflict, reused type), or a dimension that fails
   to construct (rolled back), it logs a warning and returns `null`; the dimension's files are kept and later loads
   still work. The return type was annotated `@NotNull` and is now `@Nullable` (the erased signature is unchanged).
   Callers should check for `null`; Galacticraft-Fabric already does.
6. **Networking uses Fabric payloads instead of BadPackets.**
   - The payloads are `dynamicdimensions:create_dimension`, `dynamicdimensions:remove_dimension` and
     `dynamicdimensions:sync_dimensions`.
   - The `S2CPackets.CreateDimension` record component was renamed to `dimensionType`.
   - The type is encoded with `DimensionType.NETWORK_CODEC`.
   - This is internal (`impl`) and only matters to mods that send these packets themselves.
   - BadPackets is no longer a dependency.
7. **The Sable physics compat is removed.** There is no 26.2 Sable. `DynamicDimensionProperties` are still stored and
   returned by `get/set/clearDimensionProperties`, but this library does not act on them.
8. **On a singleplayer or LAN host, the client receiver no longer registers or unregisters the dimension type.**
   - The integrated-server client shares the server's registry instances (`handleConfigurationFinished`), so the server
     has already done it.
   - Remote clients and LAN guests still mirror the change.
   - This is visible only if you inspect the client registry from a payload handler.
9. **Commands and config.**
   - `config/dynamic_dimensions.json` is read **once**, at mod initialisation. Editing the file needs a restart.
   - `enable_commands` and `command_permission_level` are read when the command dispatcher is built (server start and
     `/reload`). A value changed through the config API therefore takes effect at the next start or `/reload`.
   - `command_permission_level` must be 0..4. An out-of-range value in the file is replaced by 4 (owners only) with a
     warning, instead of being clamped to 0 (everyone) by `PermissionLevel.byId`. The config setter throws
     `IllegalArgumentException` for an out-of-range value.
   - Both `/dynamicdimension` and `/dyndim` require the permission.
   - The default is unchanged: commands off.
10. **Unload and delete can now fail and keep the dimension.** A flush that takes longer than 10 s, a save failure
    (including a write failure vanilla only logs) or a player that cannot be moved out aborts the removal (`false`, the
    dimension stays loaded, nothing is deleted). A failure while closing quarantines the id until restart. When an
    unload or delete is queued (called while levels tick), the call returns `true` and the outcome is in the log.
11. **`DimensionRemovedCallback` timing.** It fires after the level has been saved, right before it is closed (1.21.1:
    before saving). The level is still fully usable inside the callback. A player a callback moves into the level is
    moved out again.
12. **The lang file moved to client resources** (`assets/dynamicdimensions/lang/en_us.json`). The existing keys are unchanged;
    success messages, `command.dynamicdimensions.delete.failed` and `dynamicdimensions.disconnect.apply_timeout` were
    added (with English fallbacks on the server).
13. **Added internal helpers**, not API: `DynamicDimensionRegistryImpl#dynamicDimensions()`, `#startupLoader()`,
    `#isQuarantined()`, `#isTypeRetired()`, `#findCreateProblem()`, `DynamicDimensionsCommands.copyOverworldType(RegistryAccess)` and
    `RegistryUtil.registerUnfreezeExact`. The `RegistryUtil.registerUnfreeze` and `unregister` signatures are unchanged.
14. **Artifact and POM.**
    - One artifact, `dynamicdimensions-fabric`. There are no longer `-common` or `-neoforge` artifacts.
    - Loom is non-remapping, so consumers use `implementation`, not `modImplementation`.
    - The POM declares `fabric-loader` and full `fabric-api` 0.156.0+26.2 with **runtime** scope. The four Fabric API
      modules the library compiles against (`fabric-api-base`, `fabric-command-api-v2`, `fabric-lifecycle-events-v1`,
      `fabric-networking-api-v1`) are `compileOnly`, because they are part of `fabric-api` and nothing Fabric-specific
      appears in the public API. A consumer that compiles against Fabric API declares it itself.
15. **Removed dimension types stay registered until the server stops** ("retired"). `registryAccess()` still
    contains the type of a removed dimension; use `anyDimensionExists`/`getLevel` to ask whether a dimension exists.
    Creating a dimension with the same id reuses the entry.

The `DimensionType` reuse rule is not new: a type *instance* that is already registered under another id is rejected
with an ERROR log and `null`. Pass a fresh instance.

## Deviations from upstream

- Fabric only; NeoForge has been removed. The project is a single module (see above).
- Sable compat has been dropped (point 7 above).
- `PrimaryLevelDataMixin` was removed. Its job, keeping dynamic stems out of `level.dat`, is already done by vanilla in
  26.2. The restart test shows that stems do not come back without the callback.
- The unload procedure was rewritten to follow 26.2's `stopServer` (see "Removal procedure"). The old accessor-based
  distance-manager purge has no equivalent in 26.2.
- Storage validation, storage-failure tracking, retired dimension types, the client apply timeout, the join-time sync
  and the configuration-phase spawn fix are new; 1.21.1 had none of them.
- 1.21.1 unregistered a removed dimension type and ticked a new level once inside `addLevel`. The port retires the
  type (raw ids never shift) and lets the level tick with the others from the next tick.
- Upstream's GameTests (`Assertions`, NeoForge structure files) were replaced. There is a new server suite (23 tests)
  and a new client GameTest suite that uses Fabric's GameTest APIs.
- The CI workflows were updated for a single module and Java 25. The `spotlessCheck` step was dropped because the
  single-module build has no Spotless. License headers were kept by hand.

## Review fix pass

An independent review blocked the first version of this port. Every finding was checked against the code and the 26.2
sources. All were confirmed and fixed or mitigated; none was rejected.

| # | Finding | Status | What changed | Covered by |
|---|---|---|---|---|
| 1 | Storage directories can overlap; delete is a recursive delete of whatever the path points at | Fixed | `DimensionStorage` validation on create/load/delete; symlink-safe, bounded delete of exactly the owned directory | `storageConflictsAreRefused` (nested ids, reserved segments, `..`, a symlink, data above and below) |
| 2 | `/dyndim` redirect bypasses the permission requirement | Fixed | Both roots carry `permission()` | `lowPermissionSourceIsDenied` (a source one level below the configured level is denied on both roots and all four subcommands; an owner is allowed) |
| 3a | Netty decodes raw ids before the client applies the change | Fixed | Decode-time apply hook on the client | client `middleRemovalThenTeleport` |
| 3b | A middle removal shifts raw ids of in-flight packets | Fixed; redone in the second pass (#2, #4) | ~~Network barrier before unregistering~~ → removed types are retired, so raw ids never shift | client `middleRemovalThenTeleport` (now asserts the later entry's raw id is unchanged and the client renders the right level) |
| 3c | A callback registering another dimension reverses the payload order | Fixed | Create payload sent before callbacks; nested operations queued FIFO | `callbacksMayReenterTheRegistry`, client `nestedCreation` |
| 4 | Create/remove during configuration/login is missed | Fixed | Join-time `sync_dimensions` payload, re-sent create payload, `PrepareSpawnTaskMixin` spawn restart, `PlayerListMixin` backstop | client `changesDuringConfiguration`, `spawnLevelRemoved` (mutation-checked), `dimensionTypeMirrorReconciles` |
| 5 | Unload drain unbounded; save/close failure still unregisters and deletes | Fixed (flush bounded); mitigated (vanilla IO waits); completed in the second pass (#5) | Flush bounded to 10 s with abort; save failure aborts; close failure quarantines; logged-only failures now count | `unloadDynamicDimension`, `reloadDynamicDimension`, `flushTimeoutKeepsDimension`, `writeFailureKeepsDimension`, `closeFailureQuarantinesDimension` |
| 6 | Startup loader does not validate; a failure leaves registrations behind | Fixed; changed in the second pass (#9) | Validate first, roll back on construction failure; ~~throw on rejection~~ → log and return `null` | `startupLoaderValidatesAndRollsBack` |
| 7 | No thread checks; two `tickChildren` HEAD injections; reentrancy | Fixed | `requireServerThread` on every mutating call; one HEAD hook; `opDepth` queue | `offThreadCallsAreRejected` (7 calls), `callbacksMayReenterTheRegistry` |
| 8a | A custom `PlayerRemover` can leave players behind | Fixed | Fallback chain, abort if anyone remains | `evacuationFallsBackForBadRemovers` (a throwing and a do-nothing remover) |
| 8b | The `DEFAULT` fallback can place players unsafely | Fixed | World spawn through `adjustSpawnLocation` | `evacuationFallsBackForBadRemovers` (`noCollision`, above `minY`), client rejoin scenario |
| 9a | Properties are erased when a request is rejected | Fixed | Validate before touching properties; restore on failure (also in the API's default loader method) | `propertiesSurviveRejectedRequests` |
| 9b | Removed holders keep their tags | Fixed for unregistered entries (stems, client reconciliation); dimension types are now retired and keep their tags on purpose (second pass #4) | `unregister` clears the holder's tag set | `registryStaysConsistentAfterMiddleRemoval`, `dimensionTypeMirrorReconciles` |
| 10 | Config never re-read (docs claimed otherwise); a negative level clamps to 0; no range check | Fixed | Docs corrected (read once); invalid level becomes 4; setter validates | `configRejectsInvalidPermissionLevels` |
| 11a | Docs claim POM compile scope; POM has four redundant Fabric API modules | Fixed | Modules are `compileOnly`; docs describe the actual POM | jar/POM audit below |
| 11b | Docs say 10 GameTests but there are 9 | Fixed | The runner's count includes vanilla's built-in `minecraft:always_pass`; docs now give both numbers | `runGameTest` log |
| 11c | Middle-removal test does not check tags | Fixed; tags over the network are now covered by the second pass (#4) | The test binds a tag to the middle holder | `registryStaysConsistentAfterMiddleRemoval`, client `reloadThenMiddleRemoval` |
| 11d | Client test lacks a middle removal over the network | Fixed | New dedicated-server scenario | client `middleRemovalThenTeleport` |

### Second review pass

A second review found five blockers, four should-fix items and two nits. Each was first checked against upstream
1.21.1 (`cb83d22`). Anything that can lose world data, and anything the port introduced, is fixed. Defects that are
purely upstream behaviour and cannot lose data are kept and listed under "Known upstream limitations".

| # | Finding | Origin | Status | What changed | Covered by |
|---|---|---|---|---|---|
| 1 | Deletion and validation disagree: validation scans 32 levels but deletion walks deeper; a symlinked `dimensions` root, junctions/reparse points and trailing-dot names slip through | Port (`DimensionStorage` is new) | Fixed | The real-path-anchored root; links, junctions, reparse points and special files refused on the way down and below; portable names only (`FileUtil.isPathPartPortable`); a real-path equality check; one `MAX_DEPTH` (32) for validation and deletion; deletion verifies the whole tree before it deletes anything | `deletionStaysInsideCheckedStorage` (trailing-dot ids and namespaces, an empty namespace, a symlinked namespace folder, a link below the directory and a tree deeper than 32 levels: the dimension is removed but nothing is deleted, and the data behind the link survives), `storageConflictsAreRefused`. Junctions and reparse points are Windows-only and not exercised on Linux |
| 2 | Network timeouts: the server barrier parks the tick thread (2 s); the client falls back after 5 s and may misdecode | Port (barrier and decode hook are new) | Fixed | The barrier is removed: raw ids never shift (retired types), so the server never waits on the network. The client waits up to 15 s for its own thread, then disconnects with a translated message | client `slowClientIsDisconnected` (500 ms limit, stalled client thread: the client lands on the disconnect screen with `dynamicdimensions.disconnect.apply_timeout`; the server keeps running and later deletes the dimension), `middleRemovalThenTeleport` |
| 3 | Join reconciliation fixes the order but not the definitions; a dimension created in Fabric `JOIN` misses the joining client | Port (join sync is new) | Fixed | The sync payload carries the current definitions of all library-owned types (retired ones included) and the client rebinds changed definitions after validating everything; players between the sync and `placeNewPlayer` RETURN receive create/remove payloads | client `createdOnJoin` (a `JOIN` listener creates `client_ds_join`; the client knows it and can enter it), `dimensionTypeMirrorReconciles` (definition-only sync, failed sync changes nothing) |
| 4 | On `/reload`, a tags packet can bind a tag to the wrong type when a middle removal is applied before an earlier tags packet resolves | Port (re-packing raw ids is new; 1.21.1 also unregistered types but had no ordering design at all) | Fixed | Removed dimension types are retired (kept with their raw id until the server stops) instead of unregistered, so a raw id never changes meaning while the server runs | client `reloadThenMiddleRemoval` (`/reload` with a `dimension_type` tag on `c`, then delete `b` immediately; server and client tag both equal `{c}`, registries match) |
| 5 | A failed save or close can still lead to deletion | Upstream (1.21.1 deleted unconditionally); data loss | Fixed | Write and close failures vanilla only logs are recorded (`StorageFailures`, four mixins); a failure since the pre-save mark aborts before close or quarantines after close; nothing is unregistered or deleted unless both succeeded | `flushTimeoutKeepsDimension`, `writeFailureKeepsDimension`, `closeFailureQuarantinesDimension` (each fault-injected: a chunk system that never idles, failing region writes, a failing region close; the region files and saved blocks survive, the level stays loaded (flush, write; once the fault is cleared a later delete succeeds) or is quarantined with its stem kept and its id blocked (close)) |
| 6 | Players moved in by `DimensionRemovedCallback`/`UNLOAD` are not rechecked | Upstream (callbacks fired before an unconditional close) | Fixed | Occupants are checked after the callbacks, evacuated with `DEFAULT`, and the removal aborts if that fails | `playersMovedInByRemovalCallbacksAreEvacuated` |
| 7 | `PrepareSpawnTaskMixin` restarts at the saved/world coordinates of the wrong level, searches without a bound and is untested at `spawnPlayer` | Port (mixin is new) | Fixed | Suggestion is the world spawn position only if the world spawn is in the spawn level, else `(0, sea level, 0)`; the `spawnPlayer` restart is bounded to 10 s, then the player is disconnected | client `spawnLevelRemoved` (during the search, and right before `spawnPlayer` with the world spawn moved into the removed dimension) |
| 8 | `addLevel` ticks the new level by hand; initialised components are not closed when construction fails | Upstream (1.21.1 `level.tick(() -> true)`; no cleanup) | Fixed: manual tick removed; a level that was built but failed to initialise is closed. Documented: a level whose constructor throws cannot be closed (see "Known upstream limitations") | — | every create (levels tick normally from the next tick), `startupLoaderValidatesAndRollsBack` (construction failure rolled back) |
| 9 | A legacy Galacticraft satellite whose id now collides stops the server at startup | Port (the throwing loader was new) | Fixed | The startup loader logs and returns `null` for that dimension; its data is kept; other dimensions load. Galacticraft-Fabric already skips and keeps a satellite on `null` | `startupLoaderValidatesAndRollsBack` (collision skipped, marker file kept, the next load succeeds) |
| 10 | `set/clearDimensionProperties` are not guarded off-thread | Upstream (no thread checks at all) | Fixed (one line each) | `requireServerThread` | `offThreadCallsAreRejected` (now 9 calls) |
| 11 | The second create payload goes to every player | Port (the re-announce is new) | Fixed | Only players that did not receive the first payload get the second | client `nestedCreation`, `createdOnJoin`, `changesDuringConfiguration` (registries match after each) |

### Third review pass

| Finding | Fix | Coverage |
|---|---|---|
| Storage aliases and linked data | Compare normalized and real dimension directory paths. Validate each entry before load and delete. | `aliasedStorageIdsConflict`, `linkedDataFoldersAreRefused`, `deletionStaysInsideCheckedStorage` |
| Pending and failed writes | Drain saved data and all three region workers before closing. Keep failures tied to the data type or chunk position until its write succeeds. | `queuedSavedDataWriteIsAwaited`, `savedDataQueuedByRemovalCallbackIsAwaited`, `failedSavedDataWriteAbortsRemoval`, `failedChunkWriteBlocksRemovalUntilRewritten`, `failedChunkSerializationBlocksRemovalUntilRewritten` |
| Packet encoding during rebind | Resolve raw ids from the stable holder identity. | `rebindDoesNotRaceHolderEncoding`, client `recreatedWithAnotherType` |
| Registry growth | Cap the encoded join payload at 512 KiB, including retired type definitions. | `syncBudgetLimitsNewTypeIds` |
| Quarantined levels on clients | Send a level removal update and retain the type, stem and files. | `closeFailureQuarantinesDimension`, client `quarantineRemovesClientLevel` |

## Tests

### Server GameTests (`src/gametest/.../DynamicDimensionsGametest.java`)

All 32 library GameTests passed in the final offline build, including the third-pass tests listed above. The runner
reported 33 required tests passed, including vanilla's `minecraft:always_pass` instance.

The Java 25 `javap -protected -s` output matches commit `76449cb` for all seven API classes and `RegistryUtil`.

| Test | Proves |
|---|---|
| `createPopulateAndDeleteDimension` | Runtime creation; the flat generator output is correct; blocks are placed; a pig is teleported in and lives in the new level; delete removes the level, its stem and its files, retires its type, and leaves the registries consistent |
| `playersAreEvacuatedOnDelete` | A player (FakePlayer) inside a deleted dimension is moved alive to the overworld and is tracked there |
| `unloadDynamicDimension` | Unload drops the level and its registry entries but keeps the files |
| `reloadDynamicDimension` | Unload then load restores the placed blocks from disk |
| `recreateDynamicDimension` | Create on an existing id wipes the old data |
| `removedDimensionsDelete` | Delete removes the directory |
| `registryStaysConsistentAfterMiddleRemoval` | Removing a middle entry retires its type: it keeps its raw id (later raw ids do not shift), its holder is bound to a copy, and the original `DimensionType` instance is released and can be used by a new dimension; ids, keys and holders stay consistent |
| `invalidRequestsAreRefused` | Vanilla ids cannot be created, deleted or unloaded; a duplicate id or a reused type instance is refused |
| `commandsManageDimensions` | `/dynamicdimension` and `/dyndim`: create (plain and with NBT; the generator and type are decoded correctly), the duplicate and overworld failures, unload keeps files, delete removes files, load restores blocks |
| `storageConflictsAreRefused` | Ids above or below a live dimension's folder, reserved/empty/`.`/`..` segments, a symlinked folder (the file behind it survives), level data in a parent folder and level data nested below the folder are all refused, and nothing is registered for them; the nested data survives the refused create and load |
| `lowPermissionSourceIsDenied` | Both command roots and all four subcommands deny a source below the configured level and allow an owner |
| `configRejectsInvalidPermissionLevels` | −1 and 5 are sanitised to 4; the setter throws; 0..4 are accepted |
| `startupLoaderValidatesAndRollsBack` | The startup loader returns `null` for rejected ids before registering anything; a colliding id is skipped with its files intact and the next load still succeeds; a deliberate construction failure returns `null` and is rolled back (also through the runtime API) |
| `propertiesSurviveRejectedRequests` | Properties of a live dimension survive a rejected create/load carrying other properties; a failed request does not leave properties behind; delete clears them |
| `offThreadCallsAreRejected` | Nine API calls (including `set/clearDimensionProperties`) made from another thread throw and change nothing |
| `callbacksMayReenterTheRegistry` | A `DimensionAddedCallback` that throws, plus one that deletes the new dimension and creates another, leaves a consistent state |
| `evacuationFallsBackForBadRemovers` | Players left behind by a throwing or a do-nothing remover end up in the overworld at a safe spot |
| `dimensionTypeMirrorReconciles` | The client-side reconciliation of a scratch registry against a server order (removals in the middle, additions, unknown entries); a definition-only sync rebinds in place; a failed sync changes nothing; a create over a known (retired) id rebinds it with the same raw id; one instance cannot be bound to two ids |
| `flushTimeoutKeepsDimension` | A chunk system that never becomes idle (fault-injected) makes the removal time out after 10 s: the same level stays loaded with its files and blocks; once idle, delete succeeds |
| `writeFailureKeepsDimension` | Region writes that fail (vanilla only logs them) abort the removal: the level stays loaded, files and saved blocks survive; once writes work, delete succeeds |
| `closeFailureQuarantinesDimension` | A region close that fails quarantines the dimension: stem and files kept, id blocked, nothing deleted |
| `playersMovedInByRemovalCallbacksAreEvacuated` | A `DimensionRemovedCallback` that teleports a player into the dimension being removed: the player ends up in the overworld and the removal completes |
| `deletionStaysInsideCheckedStorage` | Trailing-dot ids and namespaces and an empty namespace are refused; a dimension below a symlinked namespace folder is refused; deleting a dimension with a link below its directory or a tree deeper than 32 levels removes the dimension but deletes nothing (the link, its target and the deep data survive, and the directory cannot be reused until it is gone) |

### Client GameTests (`src/gametest/.../client/DynamicDimensionsClientGametest.java`): pass, headless (`xvfb-run`)

1. **Singleplayer.**
   - Joins a new world.
   - Creates `client_sp` while connected; the client learns it through the create payload.
   - Builds a wall and teleports the player in. The client is in the dimension, uses the synced type, and renders it
     (screenshot).
   - Deletes the dimension with the player inside. The player is back in the overworld and still connected. Both
     sides have dropped the level key and kept the retired type (screenshot).
   - The client and server registries match id-for-id after each step.
2. **Singleplayer restart (consumer flow).**
   - A `DynamicDimensionLoadCallback` creates `client_restart` at startup. The client knows it at join.
   - Blocks are built, the player enters, and the world is closed.
   - Reopening the world puts the player back inside the dimension, with the blocks intact and rendered (screenshot).
   - Reopening again without the callback puts the player in the overworld, and the dimension is unknown (screenshot).
3. **Dedicated server (a real network connection, so the payload codecs and the decode order are exercised).**
   - `client_ds_early` is created before `connect()` and arrives through configuration-phase registry sync.
   - `client_ds` is created while connected; the player enters (screenshot), it is deleted, and the player lands in
     the overworld (screenshot).
   - The player then enters and deletes `client_ds_early`, a dimension whose raw id sits after a removed entry.
   - `middleRemovalThenTeleport`: creates `a`, `b`, `c`; one server task deletes `b` and teleports the player into
     `c`. The client lands in `c` with `c`'s type and sees the marker block (screenshot).
   - `nestedCreation`: an added-callback creates a child dimension; the client learns both in order.
   - `reloadThenMiddleRemoval`: creates `tag_a`, `tag_b`, `tag_c` (a test datapack tags `tag_c` in
     `dynamicdimensions:reload_test`), reloads the server's resources and deletes `tag_b` on the server thread right after the reload
     completes and broadcasts the tags packet, so the removal follows the tags packet back-to-back. Server and client tag both contain exactly `tag_c`, and the registries match.
   - `quarantineRemovesClientLevel` injects a close failure. The server keeps the type and stem, and the connected
     client drops the level key while its registry stays aligned with the server.
   - `recreatedWithAnotherType` deletes a dimension and creates it again in the same server task with a brighter
     type. The client enters using the new type and both sides keep the original raw id.
4. **Dedicated server, configuration phase.**
   - `changesDuringConfiguration`: while the joining player is in configuration, a hook creates `late` and deletes
     `mid`. After the join the client knows `late`, has forgotten `mid`, and the registries match; the player enters
     `late` (screenshot).
   - `spawnLevelRemoved` (during the search): the player logs out inside `client_ds_rejoin`; on reconnect a hook
     deletes it after the spawn level was chosen. The player is spawned in the overworld at a safe spot and stays
     connected (screenshot).
   - `spawnLevelRemoved` (right before `spawnPlayer`): the same with `client_ds_rejoin_late`, deleted after the spawn
     search finished. The world spawn is moved into the removed dimension at (4000, 4000); the player lands in the
     overworld within 64 blocks of the origin, not at the removed dimension's coordinates (screenshot).
   - `createdOnJoin`: a Fabric `JOIN` listener creates `client_ds_join` while the player joins; the client knows it,
     the registries match, and the player enters it.
5. **Dedicated server, slow client** (last, because it ends the connection).
   - `slowClientIsDisconnected`: with a 500 ms apply limit, the test creates `client_ds_slow` while the client thread
     is held. The client disconnects to a `DisconnectedScreen` whose reason is
     `dynamicdimensions.disconnect.apply_timeout` (screenshot); the server keeps running and deletes the dimension.

Screenshots (kept in `docs/screenshots/`, all inspected; two scenarios added in the second pass also take
screenshots, `…-rejoined-after-spawn-level-removed-late` and `…-apply-timeout-disconnect`, which are not committed):

| File | Shows |
|---|---|
| `dynamicdimensions-singleplayer-inside-dimension.png` | The coloured block wall and glowstone on the flat dynamic dimension |
| `dynamicdimensions-singleplayer-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_sp was removed." |
| `dynamicdimensions-restart-rejoined-inside-dimension.png` | After reopening the world: the player is back inside `client_restart`, with the wall and glowstone intact |
| `dynamicdimensions-restart-without-callback-overworld.png` | Reopened without the callback: the player is in the overworld, with no crash and no disconnect |
| `dynamicdimensions-dedicated-inside-dimension.png` | The same wall rendered over a real dedicated-server connection (vanilla offline-mode toasts are visible) |
| `dynamicdimensions-dedicated-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_ds was removed." |
| `dynamicdimensions-dedicated-after-middle-removal.png` | Inside `client_ds_c` right after `client_ds_b` was removed: the glowstone marker placed in `c` is rendered (the client resolved `c` after the raw-id shift) |
| `dynamicdimensions-dedicated-created-during-configuration.png` | Inside `client_ds_late`, a dimension created while the player was in the configuration phase |
| `dynamicdimensions-dedicated-rejoined-after-spawn-level-removed.png` | Overworld after reconnecting into a dimension that was removed during configuration |

## Commands used

```sh
export JAVA_HOME=/home/naki/.local/opt/android-studio/jbr
flock /tmp/mcmods-game.lock ./gradlew clean build --offline --console plain        # compiles, jars, runs server GameTests
flock /tmp/mcmods-game.lock ./gradlew runGameTest --offline --console plain        # server GameTests only
ALSOFT_DRIVERS=null flock /tmp/mcmods-game.lock xvfb-run -a ./gradlew runClientGameTest --offline --console plain
echo eula=true > run/eula.txt
(sleep 150; echo stop) | timeout 300 flock /tmp/mcmods-game.lock ./gradlew runServer --offline --console plain
./gradlew publishToMavenLocal --offline
```

## Known gaps

- `DynamicDimensionProperties` are stored but not applied, because the only consumer was the Sable compat.
- The dimension list is not persisted. This is upstream's documented contract: consumers re-create dimensions through
  `DynamicDimensionLoadCallback`.
- Not tested in a real launcher instance (Prism) or with other mods installed. All in-game testing is in the Loom
  dev runtime with full Fabric API.
- CI client GameTests are not wired up; the workflows run the server GameTests only.
- **Retired dimension types accumulate.** Each removed dimension leaves its type registered until the server stops.
  Re-creating the same id reuses the entry. Creation is refused when the projected join payload would exceed 512 KiB.
- **Quarantine.** A quarantined id keeps its registry entries and files until restart, and cannot be created, loaded or
  deleted in the meantime.
- **Failed writes without a retry snapshot.** Each region worker retains up to 64 snapshots of failed writes. If a
  snapshot could not be retained or serialization produced no snapshot, removal waits for a successful write of
  the same position. The affected level and files stay in place while the failure is outstanding.
- **Windows-only storage checks.** Junctions and reparse points are refused, but the tests run on Linux and only
  exercise symbolic links.
- **Test-only chat toast.** The client screenshots from the dedicated server show vanilla's "Chat messages can't be
  verified" toast, caused by offline auth in the test runtime.

## Known upstream limitations

These behaviours come from upstream 1.21.1 or vanilla and remain relevant to consumers of the port.

- **Vanilla IO waits.** The chunk flush is bounded, but `ServerLevel#save` and `#close` wait on vanilla's IO workers
  without a timeout, as vanilla's own shutdown does (and upstream did). A hung disk can still stall the server thread;
  a timeout there would need to abandon in-flight writes.
- **A level whose constructor throws is not closed.** The registrations are rolled back and a level that was built but
  failed to initialise is closed, but if the `ServerLevel` constructor itself throws, the partly built chunk cache (and
  its IO worker threads) cannot be reached to close it. Upstream had no cleanup at all; vanilla offers no safe way to
  close a half-constructed level.
- **A failed write can leave changes only in memory.** Removal stops if a write remains unresolved. Changes after a
  chunk's last successful write may still be in memory. A successful rewrite is needed to persist those changes.
- **Callbacks may fire for a removal that does not complete.** `DimensionRemovedCallback` and Fabric `UNLOAD` fire
  before the level is closed. If the post-callback evacuation or the close then fails, the dimension stays loaded or
  is quarantined although listeners were told it was removed. Upstream also fired the callback before steps that
  could fail; moving it after the close would make the level unusable inside the callback.
- **Saved coordinates at startup.** If a player's saved dimension is missing at startup (not removed while
  connecting), vanilla keeps their saved coordinates in the fallback level. That is vanilla behaviour, unchanged here.

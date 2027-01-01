# Code map: Intercooler

Where things are and what to read for which change. Correct the lines your update touched; leave the rest alone.
Checked against 1.3.2. Code: `src/main/java/com/ryanmichalak/intercooler/`.

## How a chunk is stored
`mixin/RegionFileStorageMixin` swaps the game's region files for `linear/LinearBackedRegionFile`, which reads and writes `linear/LinearRegionFile` (a `.linear` file). `linear/IcRegionCodec` turns that into bytes. Fresh chunks are "hot" (packed one by one, fast); quiet regions become "cold" (packed together, small) in `linear/IdleRecompressor`.

## Read this for that change

| Change | Read first | Then, if needed |
|---|---|---|
| File format | `linear/IcRegionCodec` | `linear/NbtColumnCodec` (cold layout), `linear/IcDictionaries` |
| Chunk loading speed, open regions in memory | `linear/LinearRegionFile` (2,200 lines: search for the method), `linear/RegionPacker` | `StoragePolicyManager` |
| Cold packing: when, how fast | `linear/IdleRecompressor`, `linear/ColdGate` | `PlayerProximity`, `HeapGauge` |
| Dropping stored light | `linear/NbtLightStripper` | `voxyserver/ChunkRelight` puts it back |
| Out of memory | `HeapGauge`, `StoragePolicyManager` | `linear/ColdGate` |
| Safe writing, backups | `linear/AtomicFiles`, `linear/RegionFileGuard` | `command/BackupSyncer` |
| A command | `command/IntercoolerCommandRegistrar` (search for its name) | the class it calls |
| A setting | `config/IntercoolerConfig`, `config/FabricIntercoolerConfig`, `config/FabricConfigIO` (all three) | the two `fabricfamily/` bootstraps, if the setting is passed on at startup |
| Voxy, single player | `voxy/VoxyCompatAutoImporter`, `linear/VoxyMcaStager` | |
| VoxyServer | `voxyserver/RegionLodImport` | `mixin/voxyserver/` |
| Converting from or to the game's format | `linear/MCAConverter`, `BulkMcaConverter`, `LinearExporter` | |
| A new Minecraft version | `gradle/minecraft-versions.txt`, `minecraftapi/`, `mc263/` | `tools/check-minecraft-versions.py` |

## Key couplings
Only follow one of these if the signature, contract, config key or data format on the left changes.
- **`.linear` header or chunk table** (`LinearRegionFile`, `IcRegionCodec`): also parsed by `RegionTierScanner`, `LinearChunkReader` and, outside this repo, TTD's `continuity/LandMap`. Region file names are read by TD Core's `ExistingChunks`.
- **`IcDictionaries`:** old files name a dictionary by id, so built-in ones never change.
- **Storage threads:** everything reached from `RegionFileStorageMixin` runs on the game's or C2ME's storage thread. Slow work there stalls every chunk.
- **Region swaps:** `LinearRegionFile` and `IdleRecompressor` write the same file from different threads. Both go through `RegionFileGuard` and `AtomicFiles`.
- **A config key:** `IntercoolerConfig`, `FabricIntercoolerConfig`, `FabricConfigIO` and both `fabricfamily/` bootstraps.
- **Voxy and VoxyServer:** the mixins match one version of their code; `VoxyServerMixinPlugin` decides.

## Tests (`src/test/`)
`ReleasedFilesTest` (files of released versions still load), `NbtColumnCodecTest` and `ColdPartsTest` (format), `AtomicFilesRetryTest`, `LinearRegionFileRecoveryTest`, `StoragePolicyScenarioTest`.

## No need to reread
- `command/GraphSampler`, `GraphStat`, `SvgGraphRenderer`: graph output only.
- `linear/BrotliSupport`, `ZstdSupport`, `CompressionAlgorithm`: library glue, rarely changes.
- `loaderfamilies/`, `targets/`: thin start-up layers from the original mod.
- `tools/benchmark/`, `benchmarks/`, `releases/`.

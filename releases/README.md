# Releases

Each release has its own folder. Inside it, a build that has several files (jar parts plus a download script) gets its own subfolder. A build that is a single jar sits directly in the release folder.

Only the current release sits at the top of this folder. Every older release is in [`archived releases/`](archived%20releases/).

- [`1.3.2/`](1.3.2/): Minecraft 26.1 to 26.4.1, one jar in `1.3.2/26.1-26.4/` (current)
- [`archived releases/1.3.1/`](archived%20releases/1.3.1/): Minecraft 26.1 to 26.4.1
- [`archived releases/1.3.0/`](archived%20releases/1.3.0/): Minecraft 26.1 to 26.4.1
- [`archived releases/1.2.0/`](archived%20releases/1.2.0/): Minecraft 26.1 to 26.4.1
- [`archived releases/1.1.0/`](archived%20releases/1.1.0/): Minecraft 26.1 to 26.4.1
- [`archived releases/1.0.7/`](archived%20releases/1.0.7/): Minecraft 26.1 to 26.4.1
- [`archived releases/1.0.6/`](archived%20releases/1.0.6/): Minecraft 26.3
- [`archived releases/1.0.5/`](archived%20releases/1.0.5/): Minecraft 26.3
- [`archived releases/1.0.4/`](archived%20releases/1.0.4/): Minecraft 26.3
- [`archived releases/1.0.3/`](archived%20releases/1.0.3/): Minecraft 26.3
- [`archived releases/1.0.2/`](archived%20releases/1.0.2/): Minecraft 26.3
- [`archived releases/1.0.1/`](archived%20releases/1.0.1/): Minecraft 26.3
- [`archived releases/1.0.0/`](archived%20releases/1.0.0/): Minecraft 26.3

## 1.3.2 – Long Memory, for Minecraft 26.1 to 26.4.1 (current)

Download [`intercooler-1.3.2.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.3.2/26.1-26.4/intercooler-1.3.2.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.3.2.txt`](1.3.2/26.1-26.4/SHA256SUMS-1.3.2.txt).

Changes since 1.3.1, all about [Voxy](https://modrinth.com/mod/voxy) in singleplayer:

- **`/intercooler voxy-compat auto` works on worlds packed without light** (`coldStripLight`). Their distant terrain used to come out black. The light is now worked out while importing; the chunks on disk are not changed.
- **Several regions are prepared at once** (up to 4, fewer on a small heap or few CPU cores).

Use it once on a pre-generated world. Voxy only knows chunks that have been loaded near you, so when you fly faster than chunks load, the terrain behind you has holes. After the import Voxy has every generated chunk, whether you have been there or not.

The file format is unchanged: 1.0.3 and newer can read what 1.3.2 writes.

## 1.3.1 – Clear View, for Minecraft 26.1 to 26.4.1

Download [`intercooler-1.3.1.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.3.1/26.1-26.4/intercooler-1.3.1.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.3.1.txt`](archived%20releases/1.3.1/26.1-26.4/SHA256SUMS-1.3.1.txt).

Changes since 1.3.0, all about `/voxyserver import existing`:

- **About twice as fast.** Neighbouring chunks are now imported together, so each LOD section is written once or twice instead of once per chunk.

Measured on a scale 3 Terrain Diffusion world on a 4-core server with VoxyServer 1.2.5: 2,601 chunks in 14 seconds right after the start (30 with 1.3.0) and 11 once warmed up (16 with 1.3.0). LOD files take about 14 KB per chunk at that scale, several times more than the packed chunks. Light worked out for chunks packed without it was compared with the game's own light on 345 of those chunks: in shaded places sky light was within 2 levels of the original in 99.5% of blocks, block light in 92%, with the differences next to chunk borders.

The file format is unchanged: 1.0.3 and newer can read what 1.3.1 writes.

## 1.3.0 – Far Sight, for Minecraft 26.1 to 26.4.1

Download [`intercooler-1.3.0.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.3.0/26.1-26.4/intercooler-1.3.0.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.3.0.txt`](archived%20releases/1.3.0/26.1-26.4/SHA256SUMS-1.3.0.txt).

Changes since 1.2.0:

- **Works with [VoxyServer](https://modrinth.com/mod/voxyserver).** `/voxyserver import existing all` only looks for Minecraft's `.mca` files, so it found nothing in an Intercooler world. Now it reads the `.linear` files directly, hot or cold, without unpacking anything to disk. Made for VoxyServer 1.2.5. With another version whose import works differently, Intercooler says so in the log and leaves it alone.
- **LODs from chunks packed without light** (`coldStripLight`) are lit: the light is worked out while importing. The chunks on disk are not changed.
- The import uses all CPU cores but one while nobody is online, a quarter of them otherwise.

The file format is unchanged: 1.0.3 and newer can read what 1.3.0 writes.

## 1.2.0 – Light Load, for Minecraft 26.1 to 26.4.1

Download [`intercooler-1.2.0.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.2.0/26.1-26.4/intercooler-1.2.0.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.2.0.txt`](archived%20releases/1.2.0/26.1-26.4/SHA256SUMS-1.2.0.txt).

Changes since 1.1.0, all about playing on a big pregenerated world:

- **Open regions stay compressed in memory.** Loading one chunk used to unpack its whole region, 50 to 110 MB on a tall world, and dozens of those could fill the heap ("critical memory pressure", regions thrown out and read again moments later). Now only the chunks the game asks for are unpacked, and what it saves is compressed again in the background.
- **Cold files are packed in small pieces** (`coldPieceMB`, 4 MB, replaces `coldSegmentMaxMB`), so loading a chunk unpacks one piece instead of the whole region. Files packed by older versions still load, just slower the first time. Run `/intercooler cold` once to re-split them. They got about 3% bigger in a test on normal Minecraft terrain.
- The memory limit for open regions now counts everything they hold and also applies to the most used ones. Regions stay open for 10 minutes instead of 45 seconds while there is room.
- **Light is only stripped when you start a cold run yourself** (`coldStripLight`). Automatic runs used to strip it again after every visit, so the game relit and saved the same chunks over and over.
- Backups of a region file are now a plain copy instead of being compressed again at zstd level 22.
- Fixed: a region closed at the wrong moment could report a chunk as missing, or be saved with only the newest chunk in it.

Measured on 16,129 chunks of normal Minecraft terrain (an earlier version of this note wrongly said Terrain Diffusion terrain), packed cold without light, with force-loaded chunks moving across it on a 4-core server with ZGC: live byte arrays on the heap (mostly region data) took 1,509 MB with 1.1.0 and 231 MB with 1.2.0. Chunks loaded about equally fast there, because 5 GB of heap was enough for both.

The file format is unchanged: 1.0.3 and newer can read what 1.2.0 writes.

## 1.1.0 – Full Throttle, for Minecraft 26.1 to 26.4.1

Download [`intercooler-1.1.0.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.1.0/26.1-26.4/intercooler-1.1.0.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.1.0.txt`](archived%20releases/1.1.0/26.1-26.4/SHA256SUMS-1.1.0.txt).

Changes since 1.0.7, all about packing a world faster:

- **No waiting.** A run you start by command (`/intercooler afk-compress zstd start` or `/intercooler cold`) no longer pauses 3 seconds after every file while nobody is online.
- **All cores but one.** Such a run packs several files at once instead of one, as many as fit in the free heap. New setting `coldFullSpeedThreads` (0 = all CPU cores but one).
- When a player joins, or Chunky or Distant Horizons pregen starts, the run drops back to the old gentle pace from the next file on. Automatic runs always keep that pace.
- **Faster compression at levels 17 to 19** (19 is the default): zstd now works with small tables that fit in the CPU cache. Levels 20 to 22 are unchanged.
- `/intercooler afk-compress` shows percent done, how many files are being packed at once and roughly how much time is left.

Measured on a scale 3 Terrain Diffusion world (4 full regions plus 19 small files, 3 files at once on a 4-core cloud server): 159 seconds with 1.0.7, 39 seconds with 1.1.0. The packed regions came out 1.6% bigger, and every chunk was byte for byte the same as before packing.

The file format is unchanged: 1.0.7 can read what 1.1.0 packs, and files that are already packed stay as they are.

## 1.0.7 – One Jar, for Minecraft 26.1 to 26.4.1

Download [`intercooler-1.0.7.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.7/26.1-26.4/intercooler-1.0.7.jar) and put it in your `mods/` folder (replace the older Intercooler jar). The same file works on Minecraft 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. Needs Fabric Loader 0.20.1+, Fabric API for your Minecraft version and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.0.7.txt`](archived%20releases/1.0.7/26.1-26.4/SHA256SUMS-1.0.7.txt).

Changes since 1.0.6:

- **One jar for 26.1 to 26.4.1.** 1.0.6 only started on 26.3. On 26.1 and 26.2 the region storage hook now finds the older method. On 26.4 the commands are registered the way that version requires.
- **Fixed: "chunks near players stay hot" did not work in the Overworld, Nether and End.** Since 26.1, Minecraft keeps them in `dimensions/minecraft/...`, but Intercooler still looked in the old folders. So chunks around players could be packed cold, and `/intercooler cold <radius> <dimension>`, `afk-compress ... <dimension>`, `pin` and `prune-chunks` found nothing for those three dimensions.
- On 26.4 and newer, a singleplayer world with cheats off can no longer run `/intercooler` commands, because that version only accepts Minecraft's own permission check. Turn cheats on (or open to LAN with cheats) to use them. Compression itself does not depend on it.

Tested on a real server on all seven versions with C2ME, and on 26.1, 26.2, 26.3 and 26.4.1 also without it: generate chunks, pack them cold, restart, read them back. Not tested in a game client. The file format is unchanged.

## 1.0.6 for Minecraft 26.3: quiet backup shutdown

Download [`intercooler-1.0.6.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.6/intercooler-1.0.6.jar) and put it in your `mods/` folder (replace the older Intercooler jar). Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.0.6.txt`](archived%20releases/1.0.6/SHA256SUMS-1.0.6.txt).

Changes since 1.0.5:

- Fixed the `Could not create backup for r.9.-4.linear: null` warning when a world closes. A backup still running at shutdown is interrupted, which raised an exception with no message. Those are now logged at debug level as "interrupted by shutdown, will retry next time", and the backup is retried on the next start. Any other backup failure now names the exception instead of printing `null`.

## 1.0.5 for Minecraft 26.3: cold compression no longer skips regions with plenty of free memory

Download [`intercooler-1.0.5.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.5/intercooler-1.0.5.jar) and put it in your `mods/` folder (replace the older Intercooler jar). Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only. Check it against [`SHA256SUMS-1.0.5.txt`](archived%20releases/1.0.5/SHA256SUMS-1.0.5.txt).

Changes since 1.0.4:

- Fixed: cold compression skipped every region with "needs about 528 MB of free heap and only 2434 MB is free". The check kept a quarter of the heap for the game (about 2.7 GB on a 10.7 GB heap) on top of the region's needs, which was more than the free heap. It now keeps an eighth (at least 512 MB, at most 2 GB).
- Free heap now counts dead objects that G1 has not yet cleaned out of the old generation, using each memory pool's size after its last collection. Allocating that room just makes Java collect them.
- The skip message now shows the real numbers: what the region needs, what is usable, the free heap, and how much is kept for the game. It is logged once per run instead of once per region. The rest are counted in the run summary.

## 1.0.4 for Minecraft 26.3

Download [`intercooler-1.0.4.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.4/intercooler-1.0.4.jar) (single file, 9 MB) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only.

Check the download against [`SHA256SUMS-1.0.4.txt`](archived%20releases/1.0.4/SHA256SUMS-1.0.4.txt).

Changes since 1.0.3 (most of a pre-generated world stayed hot):

- New `/intercooler cold [radius] [dimension]`: packs every chunk more than `radius` chunks (default 20) from all online players into the cold tier now. Chunks near a player stay hot frames in the same file, so the area you play in is not packed only to be rewritten. `/intercooler cold stop` stops it, progress is in `/intercooler afk-compress`, and you get a summary in chat when it ends. Regions that were being saved when the pass reached them are retried once at the end.
- Automatic cold packing no longer needs the whole server to have zero chunk activity for 20 minutes, which never happens while someone is playing (every autosave reset the timer). With players online it now packs, every 10 minutes, regions nobody wrote to for 10 minutes, keeping 20 chunks around each player hot (`coldWhilePlaying`, `coldKeepHotRadius`, `coldRegionQuietMinutes`). It pauses during Chunky or Distant Horizons pregen and when the server tick is struggling.
- Bug fix: a region that was open in the cache when it was packed cold kept its old hot copy in memory, and its next save turned the whole region hot again. The cached copy is now dropped after packing.
- Files that are already as cold as a run would make them are skipped after reading only their header, and no longer use up the automatic run's per-run budget (which could keep a run re-checking the same cold files).
- The heap check before packing no longer counts a second copy of the region unless `coldStripLight` is on, so about one region-size less heap is needed and fewer regions are skipped for low memory.
- Heap readings understand ZGC and Shenandoah (post-collection usage), so their lazily collected garbage no longer looks like critical memory pressure. The resident-cache trimmer now uses the same reading instead of raw used heap.
- The region cache during Chunky/DH pregen is one slot per 512 MB of heap (8 to 32, 24 on a 12 GB heap) instead of always 8, which caused constant "cache full" flushes and reloads.
- The hot/cold tier scan (health line, `/intercooler health`) keeps an index and only rereads files whose size or modification time changed.

Worlds from 1.0.0 to 1.0.3 open unchanged. A partly cold region written by 1.0.4 is a normal Intercooler file that 1.0.3 can read too.

## 1.0.3 for Minecraft 26.3

Download [`intercooler-1.0.3.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.3/intercooler-1.0.3.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.3.txt`](archived%20releases/1.0.3/SHA256SUMS-1.0.3.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.3.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.3.txt`

Changes since 1.0.2 (fixes the crash during cold compression of tall Terrain Diffusion worlds):

- Cold compression of a very tall region (about 156 sections per chunk at scale 6) needed about 2.8 GB of heap for a single region. Regions are now packed in parts of at most 64 MB of chunk data (`coldSegmentMaxMB`), which takes the same region down to about 0.75 GB, and loading a cold region unpacks one part at a time.
- zstd now runs cold work and backups on a short-lived context with an 8 MB match window (`coldWindowLog = 23`) that is freed right after. Level 22 with zstd's own window used about 1 GB of native memory per thread, and that memory stayed allocated for the rest of the session.
- Default `coldCompressionLevel` is now 19 (within a few percent of 22 at about a third of the time). An existing config keeps its value, which is now safe either way thanks to the window cap.
- Before packing a region, Intercooler checks there is room on the heap (keeping a quarter of it for the game). If there is not, it skips that region for now and logs it once, instead of risking an out-of-memory crash.
- Any failure while cold-compressing one region is logged with the file name and skipped, and the file on disk is left as it was. Running out of memory stops the run and pauses automatic runs for 30 minutes.
- The low-memory "emergency flush" now reads heap that survives garbage collection, and runs at most once every 30 seconds, so it no longer flushes the same regions every second or two on a healthy heap.

Worlds from 1.0.0 to 1.0.2 open unchanged in 1.0.3. A tall region that 1.0.3 packs in several parts can't be read by 1.0.2 or older, so don't go back to an older Intercooler after running cold compression on a tall world (keep a world backup).

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

## 1.0.2 for Minecraft 26.3

Download [`intercooler-1.0.2.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.2/intercooler-1.0.2.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.2.txt`](archived%20releases/1.0.2/SHA256SUMS-1.0.2.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.2.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.2.txt`

Changes since 1.0.1:

- A region save whose rename is blocked for a moment by another program (Windows Defender, the search indexer) is retried up to five times, about half a second in total, instead of failing with `AccessDeniedException`. The fsync and atomic rename are unchanged.
- `cpuLoad` in slow-save warnings is real now: process load from CPU time (works even with broken Windows performance counters) plus system load where the OS reports it.
- `/intercooler health` shows CPU, heap, rename retries, and a hot / mixed / cold region breakdown with sizes, hot zstd levels and the estimated savings cold recompression would still give.
- During a Chunky or DH pregen, a health line goes to the log once a minute and once when it ends.
- The "Region cache is full" warning no longer prints `dirty=false` for the region it is flushing.

Worlds from 1.0.0 and 1.0.1 open unchanged in 1.0.2.

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

## 1.0.1 for Minecraft 26.3

Download [`intercooler-1.0.1.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.1/intercooler-1.0.1.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.1.txt`](archived%20releases/1.0.1/SHA256SUMS-1.0.1.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.1.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.1.txt`

Changes since 1.0.0:

- Every region write is now synced to disk before the atomic rename (and the folder after it), whatever `sync-chunk-writes` says. Before, cold swaps and backups were never synced, and hot saves only when `sync-chunk-writes` was on.
- Built-in dictionaries are pinned by id and checksum, so a future dictionary can never break older region files.

Worlds from 1.0.0 open unchanged in 1.0.1.

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

## 1.0.0 for Minecraft 26.3

Download [`intercooler-1.0.0.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/archived%20releases/1.0.0/intercooler-1.0.0.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.0.txt`](archived%20releases/1.0.0/SHA256SUMS-1.0.0.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.0.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.0.txt`

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

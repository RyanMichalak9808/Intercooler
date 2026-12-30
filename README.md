# Intercooler

Intercooler is a server-side Fabric mod for Minecraft 26.1 to 26.4.1 (Java 25, one jar for all of them) that makes worlds much
smaller on disk without slowing the server down. It works with a vanilla client and in
singleplayer.

It started as a fork of [LinearReader](https://github.com/Bugfunbug/LinearReader) by Bugfunbug
(MIT). Intercooler keeps LinearReader's region cache, backups, chunk pruning and commands, and
replaces the storage format and the compression pipeline. See [NOTICE.md](NOTICE.md) for
attribution and licenses. It is built for, and tested with,
[Terrain Diffusion](https://github.com/RyanMichalak9808/terrain-diffusion-mc) worlds, but works
with any world.

## How it works

Intercooler stores each region in one `.linear` file (format version `0x49`) with two tiers.

**Hot tier (live writes).** Every chunk is its own small zstd frame (level 7), compressed with a
dictionary trained on Terrain Diffusion terrain that ships inside the jar. When a region is saved,
only the chunks that changed since the last save are compressed again. Everything else is copied
as is, so a save is cheap even for a region that has been loaded for hours.

**Cold tier (idle recompression).** When the server is idle, or when you run
`/intercooler afk-compress zstd start`, whole regions are rewritten on low-priority threads: 1 or 2
while people play or the run started by itself, and all CPU cores but one, without pauses, when you
start the run by command and nobody is online. Chunk NBT is split into columns (block palettes, packed block data unpacked to bytes,
light nibbles, heightmaps, entity fields and so on), palettes are shared across the region, and
the result is compressed with zstd 19 (window capped at 8 MB and small match tables, so a cold
thread uses little native memory instead of about 1 GB at level 22). A region is packed in pieces of about 4 MB
of chunk data, and loading a chunk only unpacks the piece it is in. A region is skipped for that run, not forced,
when the heap does not have room for it. The transform is byte-exact and every cold region is
decoded and compared before it replaces the hot file. If a cold chunk is later changed, only that
chunk turns into a hot frame. The rest of the cold segment is carried over untouched until more
than half of it is outdated.

**Open regions stay compressed in memory.** A region that is in use keeps its chunks compressed and
unpacks one only when the game asks for it, so an open region costs about as much memory as its file
is big, not the 50 to 110 MB it unpacks to. Chunks the game saves are compressed again on background
threads within moments.

**Optional light stripping** (`coldStripLight = true`). A cold run you start by command drops stored
sky and block light. Minecraft relights those chunks the next time they load and saves them again,
so exploring such a world costs extra CPU time and the visited parts grow back. It saves 20 to 40%,
depending on the world. Good for a backup or a download, less so for a world people play on,
especially on a slow server. Automatic runs always keep light.

### Off the main thread

All compression, decompression and recompression runs on background threads (upstream issue
#8). Old `.mca` worlds are converted on a background thread at startup. Dirty regions are saved in
the background on both dedicated and integrated servers. The only time the server thread waits for
Intercooler is a vanilla blocking save (`/save-all flush` and shutdown), and that wait is spread
over all CPU cores.

### Crash safety

Every region write (hot saves, cold swaps, backups) goes to a temporary file, is flushed to disk
with `FileChannel.force(true)`, and then replaces the old file with an atomic rename, after which
the folder is synced too. This happens whatever `sync-chunk-writes` is set to. A crash or power
loss leaves either the old region or the complete new one, never an empty or half-written file.

On Windows, Defender or the search indexer can hold a region file open for a moment, and the
rename then fails with `AccessDeniedException`. Intercooler retries that rename up to five times
(15 to 240 ms apart, under half a second in total) before it reports the save as failed. A failed
save keeps the region dirty, so it is written again on the next flush. `/intercooler health` shows
how many renames were retried, recovered and failed.

### Health and diagnostics

`/intercooler health` also shows:

- CPU: this server's process load and the whole system's load. The process figure is measured
  from CPU time, so it works even where Windows performance counters are broken. The system
  figure needs those counters and shows `n/a` without them (`lodctr /R` in an admin prompt
  rebuilds them).
- Tiers: how many region files are hot (fast zstd frames), mixed (a cold segment plus chunks
  changed since) or cold (zstd 19), their sizes, the share of chunks that are cold, which levels
  the hot frames use, and an estimate of what cold recompression would still save. Only file
  headers are read, in the background; the numbers are at most a minute old.

While Chunky or DH pregen runs, the same figures go to `latest.log` once a minute as
`[Intercooler] Health (pregen): ...`, plus once more when the pregen ends. Slow-save warnings
show the CPU load too.

### Dictionaries

Region files store the id (a CRC32 of the exact bytes) of the dictionary their hot frames use.
Built-in dictionaries are pinned by id and SHA-256 in the code and tests, and are never edited or
removed: a retrained dictionary ships as a new file next to the old ones, so files written by any
older version still decode. A dictionary that is not built in is embedded in the region file.

### Chunky and other pregenerators

Chunky's bursts of saves are safe:

- Each region serializes its own flushes, so overlapping saves cannot interleave.
- Hot saves and cold rewrites share a per-file lock and a generation counter. A cold rewrite
  only replaces a file if nothing saved it in the meantime and the region is not dirty.
- A stress test (3 writers, a flusher and a cold recompressor hammering one region) checks that
  every chunk on disk is the newest version.

## Benchmarks

These were measured on a CPU-only headless server (4 cores, `-Xmx6G`) with Terrain Diffusion
3.4.0, seed 12345, Chunky 1.5.66. Sizes are the overworld `region` folder in bytes.

**9,409-chunk world** (Chunky square, radius 768 around 0,0):

| Format                                   | Size     | vs Anvil |
|------------------------------------------|----------|----------|
| Anvil (vanilla)                          | 124.1 MB | 1.00x    |
| LinearReader 1.3.1, hot (zstd 4)         | 77.0 MB  | 1.61x    |
| LinearReader 1.3.1, after afk-compress   | 52.9 MB  | 2.35x    |
| Intercooler, hot                         | 70.6 MB  | 1.76x    |
| Intercooler, cold                        | 44.8 MB  | 2.77x    |
| Intercooler, cold with light stripping   | 28.7 MB  | 4.33x    |

**Fresh Chunky pregen** of 2,601 new chunks: Intercooler 15.8 MB vs Anvil 34.1 MB, no errors,
and generation MSPT was the same as Anvil (P99 13.7 ms vs 20.9 ms). Reloading those chunks took
7 s vs 12 s on Anvil.

**Main thread:**

- During a cold pass over the whole 9,409-chunk world, the average MSPT never went above 0.4 ms.
- In 68 stack samples of the server thread taken during a fast reload pass, no Intercooler code
  was running.
- The tick spikes seen during fast Chunky reload passes come from vanilla chunk deserialization,
  because Intercooler delivers chunks faster than Anvil.
- `/save-all flush` after every chunk was rewritten: about 1.6–1.8 s, vs 5.5 s on Anvil.
- Stock LinearReader converted `.mca` files on the server thread at startup (5.2 s on this
  world). Intercooler converts them in the background.

## Config

`config/intercooler-server.toml` (created on first start). New keys:

| Key                    | Default | Meaning                                               |
|------------------------|---------|-------------------------------------------------------|
| `compressionLevel`     | 7       | zstd level for hot frames                             |
| `hotDictionary`        | true    | use the built-in dictionary for hot frames            |
| `coldCompressionLevel` | 19      | zstd level for the cold tier                          |
| `coldWindowLog`        | 23      | cold match window as a power of two (23 = 8 MB), 0 = zstd's choice |
| `coldPieceMB`          | 4       | chunk data packed together in one piece of a cold file; loading a chunk unpacks one piece |
| `coldStripLight`       | false   | drop stored light in cold runs started by command     |
| `coldThreads`          | 1       | cold recompression threads (1–2), low priority        |
| `coldFullSpeedThreads` | 0       | files packed at once when a run is started by command and nobody is online; 0 = all CPU cores but one |
| `coldWhilePlaying`     | true    | pack quiet regions cold in the background while players are online |
| `coldKeepHotRadius`    | 20      | chunks within this many chunks of a player stay hot when packing |
| `coldRegionQuietMinutes` | 10    | while players are online, only regions unwritten this long are packed |

## Commands

The commands are the same as LinearReader's, under `/intercooler` (for example `/intercooler health`,
`/intercooler afk-compress zstd start [dimension]`, `/intercooler export-mca start`).

New in 1.0.4: `/intercooler cold [radius] [dimension]` packs every chunk more than `radius` chunks
(default 20, `coldKeepHotRadius`) from all online players into the cold tier, right now, in every
dimension or just one. Chunks near a player stay hot in the same file, so the area you are playing in
is not packed only to be rewritten a minute later. `/intercooler cold stop` stops it; progress shows in
`/intercooler afk-compress`, and the player who started it gets a summary in chat when it finishes.

## Installing and removing

Download [`intercooler-1.3.2.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.3.2/26.1-26.4/intercooler-1.3.2.jar)
(9 MB, Minecraft 26.1 to 26.4.1, Fabric Loader 0.20.1+, Fabric API, Java 25). Checksums are in
[`releases/`](releases/), which holds only the current version; older builds are in
[`releases/archived releases/`](releases/archived%20releases/).

Drop the jar into `mods/`. Existing `.mca` worlds and stock LinearReader `.linear` worlds are
read and converted as regions are saved. Intercooler cannot be installed alongside LinearReader.

To remove it, run `/intercooler export-mca start`, replace the region files with the exported
`.mca` files, then remove the mod. Older LinearReader versions cannot read Intercooler files.

**Make a backup of your world before installing.** Intercooler replaces Minecraft's storage
engine.

## Building

```
./gradlew build
```

The jar is compiled against 26.3 and runs on every version in `gradle/minecraft-versions.txt`. `-Pmc=26.4.1` compiles against
another one. `tools/check-minecraft-versions.py <jar> <work folder>` starts a real server with the finished jar on each version,
generates and packs chunks, restarts and reads them back. Run it before every release: some differences between versions
only show up there.

This needs Java 25. The jar is written to `build/libs/`.

### Worlds must survive updates

Region files written by any released version have to stay readable. `ReleasedFilesTest` opens files that came out of the
released jars (`src/test/resources/released`), changes and repacks them, and compares every byte, on every build. When a
release changes what is written to disk, keep the old reader and add files made with that release's jar; never regenerate
or delete one.

## AI disclaimer

LinearReader was written with AI help, and Intercooler's changes were also written with AI.
All of it is tested by the automated test suite and by live server runs.

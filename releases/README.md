# Releases

Each release has its own folder. Inside it, a build that has several files (jar parts plus a download script) gets its own subfolder. A build that is a single jar sits directly in the release folder.

- [`1.0.3/`](1.0.3/): Minecraft 26.3 (current)
- [`1.0.2/`](1.0.2/): Minecraft 26.3
- [`1.0.1/`](1.0.1/): Minecraft 26.3
- [`1.0.0/`](1.0.0/): Minecraft 26.3

## 1.0.3 for Minecraft 26.3 (current)

Download [`intercooler-1.0.3.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.0.3/intercooler-1.0.3.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.3.txt`](1.0.3/SHA256SUMS-1.0.3.txt):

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

Download [`intercooler-1.0.2.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.0.2/intercooler-1.0.2.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.2.txt`](1.0.2/SHA256SUMS-1.0.2.txt):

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

Download [`intercooler-1.0.1.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.0.1/intercooler-1.0.1.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.1.txt`](1.0.1/SHA256SUMS-1.0.1.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.1.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.1.txt`

Changes since 1.0.0:

- Every region write is now synced to disk before the atomic rename (and the folder after it), whatever `sync-chunk-writes` says. Before, cold swaps and backups were never synced, and hot saves only when `sync-chunk-writes` was on.
- Built-in dictionaries are pinned by id and checksum, so a future dictionary can never break older region files.

Worlds from 1.0.0 open unchanged in 1.0.1.

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

## 1.0.0 for Minecraft 26.3

Download [`intercooler-1.0.0.jar`](https://github.com/RyanMichalak9808/Intercooler/raw/main/releases/1.0.0/intercooler-1.0.0.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.0.txt`](1.0.0/SHA256SUMS-1.0.0.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.0.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.0.txt`

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

# Releases

Each release has its own folder. Inside it, a build that has several files (jar parts plus a download script) gets its own subfolder. A build that is a single jar sits directly in the release folder.

- [`1.0.2/`](1.0.2/): Minecraft 26.3 (current)
- [`1.0.1/`](1.0.1/): Minecraft 26.3
- [`1.0.0/`](1.0.0/): Minecraft 26.3

## 1.0.2 for Minecraft 26.3 (current)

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

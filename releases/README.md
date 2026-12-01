# Releases

Each release has its own folder. Inside it, a build that has several files (jar parts plus a download script) gets its own subfolder. A build that is a single jar sits directly in the release folder.

- [`1.0.0/`](1.0.0/): Minecraft 26.3 (current)

## 1.0.0 for Minecraft 26.3 (current)

Download [`intercooler-1.0.0.jar`](https://github.com/RyanMichalak9808/LinearReaderEvolved/raw/main/releases/1.0.0/intercooler-1.0.0.jar) (single file, 9 MB, no script needed) and put it in your server's (or singleplayer) `mods/` folder. Needs Fabric Loader 0.20.1+, Fabric API and **Java 25**. Server-side only: players can join with a vanilla client.

Check the download against [`SHA256SUMS-1.0.0.txt`](1.0.0/SHA256SUMS-1.0.0.txt):

- Windows (PowerShell): `Get-FileHash intercooler-1.0.0.jar`
- Linux/macOS: `sha256sum -c SHA256SUMS-1.0.0.txt`

**Make a backup of your world before installing.** See the main [README](../README.md#installing-and-removing) for how to install and remove it.

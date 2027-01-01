# Intercooler

Fabric world compression mod, one jar for Minecraft 26.1 to 26.4.1, Java 25. Fork of LinearReader. Version: `mod_version` in `gradle.properties`.

## Build and test
- `./gradlew build`
- Boot the jar on every version: `tools/check-minecraft-versions.py <jar> <workdir> [--c2me] [versions]` (list in `gradle/minecraft-versions.txt`).
- Releases go in `releases/<version>/26.1-26.4/`.

## Code map (`src/main/java/com/ryanmichalak/intercooler/`)
- `linear/`: region format, hot and cold tiers. `command/`: `/intercooler`. `config/`: settings.
- `voxy/`, `voxyserver/`: LOD import; the VoxyServer mixins only apply when that mod is present and its code matches.

## Traps
- Built-in dictionaries (`IcDictionaries.BUILTIN`) are append only.
- `ReleasedFilesTest` reads files written by released versions. When the format changes, add files.
- All region writes go through `AtomicFiles`.
- One region of a tall TTD world can be hundreds of MB unpacked: check `HeapGauge` and never unpack more than needed.

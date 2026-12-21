# Java bridge on Android (experimental)

Opt-in build feature `java-mods`. It runs Fabric mods on a real Java VM (OpenJDK 25) inside the
game process. Fabric downloads the verified Minecraft client jar and Java libraries, then uses
the version-matched intermediary mappings to remap the client jar for Fabric's classloader.
This does **not** launch Minecraft on the JVM or connect Java mod APIs to Horizon's native world,
registries, or renderer; mods that require those integrations are not expected to work yet.

## Importing mods

There is no second import screen. The bridge reads `<files>/horizon-mods/*.jar`, the folder
Horizon's own mod import fills ("+ Pick .jar") and the Files app shows as "Mods". Jars there that
are not Fabric mods are ignored by Fabric Loader. **While that folder holds no `.jar` the bridge
stays completely off: no VM, no downloads, no memory.**

## What is in

- `crates/horizon-jvm-host`: starts the VM by `dlopen`-ing `libjvm`, preloads the runtime's own
  libraries (Android's linker does not look in a library's folder, so `libnio` could not find
  `libnet`), calls static Java methods, reports Java exceptions as text. One VM per process.
- The bridge downloads the verified Minecraft client jar and Java libraries from the pinned
  Mojang version manifest into app-private storage. It checks the client and library files against
  the manifest's SHA-1 hashes and checks the manifest against the engine's pinned client/server
  hashes. Fabric intermediary mappings are version-matched and checksum-verified; Fabric Loader
  (+ASM, Mixin) and Fabric API are pinned by SHA-256 in `fabric-libs.tsv` and `fabric-api.tsv`.
- `java/`: `MiniBoot` and `MiniGameProvider` (adapted from that project, MIT) and a hello mod.
  `tools/android_build.py --java-mods` compiles them into `assets/java/*.jar` and also packs the
  NDK's `libc++_shared.so`.
- `horizon-android` feature `java-mods`, started from `android_main.rs` on its own thread.

## What happens at run time

1. `horizon-mods` has a jar: downloads the runtime, verified Minecraft client jar/libraries,
   intermediary mappings and Fabric dependencies once.
2. Starts the VM (heap 1/16 of RAM, capped at 192 to 256 MB, serial GC) and Fabric Loader, with the hello
   mod and Fabric API added unless `horizon-mods` has its own `fabric-api` jar.
3. Logs `Java bridge: Fabric: <id> <version>` for every mod, then `proof horizon_hello ran=yes`.
4. If a start never finishes (crash or freeze), the next start skips the bridge once.
5. arm64 only. Any failure only logs; the game starts as usual.

## Entrypoints and failures

- Each mod's `main` entrypoint runs on its own. One mod that throws (for example for a missing
  Minecraft class) is logged as `entrypoint main failed <id>: ...` and the next mod still runs;
  the log ends with a `summary` line (counts, heap, time).
- `client` entrypoints are off by default: they expect a running Minecraft client. Create an
  empty file named `client-entrypoints.on` in `horizon-mods` to run them and see which fail.

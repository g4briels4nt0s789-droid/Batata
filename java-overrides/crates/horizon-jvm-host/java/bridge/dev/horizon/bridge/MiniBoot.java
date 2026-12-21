package dev.horizon.bridge;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.launch.knot.Knot;

/**
 * Starts Fabric Loader inside Horizon's JVM on Android and runs the mods' entrypoints. Called from
 * Rust (horizon-jvm-host) once the VM is up. Fabric can resolve Minecraft classes from the verified
 * client jar, but Horizon has not yet wired Minecraft APIs into its native world and renderer.
 *
 * <p>Every entrypoint runs on its own: one mod that throws is reported and the others still run
 * (before, the first failure aborted the whole start and hid the list of loaded mods). The
 * {@code client} entrypoints are off by default, because they need a running Minecraft client that
 * Horizon does not provide; creating an empty file named {@value #CLIENT_FLAG} in the mods folder
 * (or starting with {@code -Dhorizon.bridge.client=true}) turns them on to see what fails.
 *
 * <p>Adapted from FabricBoot in github.com/iaxivers/horizon-java-bridge (MIT, Copyright (c) 2026
 * Ludovic Marie and the Horizon contributors).
 */
public final class MiniBoot {
    /** File in the mods folder that turns the {@code client} entrypoints on. */
    static final String CLIENT_FLAG = "client-entrypoints.on";

    private MiniBoot() {}

    /**
     * @param args {modsDir, gameDir, gameVersion, clientJar}
     * @return one line per loaded mod ("id version"), then one "entrypoint ..." line per entrypoint
     *     run, a "summary ..." line and the "proof ..." lines; a single line starting with "ERROR"
     *     (the cause chain and first frames, one per line) when Fabric itself fails to start
     */
    public static String[] start(String[] args) {
        try {
            return run(args[0], args[1], args[2], args[3]);
        } catch (Throwable t) {
            return new String[] {"ERROR " + describe(t)};
        }
    }

    private static String[] run(String modsDir, String gameDir, String version, String clientJar) throws Exception {
        long began = System.nanoTime();
        Path game = Paths.get(gameDir).toAbsolutePath();
        Files.createDirectories(game);
        Files.createDirectories(Paths.get(modsDir));
        Path client = Paths.get(clientJar).toAbsolutePath().normalize();
        if (!Files.isRegularFile(client)) {
            throw new IOException("Verified Minecraft client jar is missing: " + client);
        }

        System.setProperty("fabric.skipMcProvider", "true");
        System.setProperty("fabric.modsFolder", modsDir);
        System.setProperty("fabric.noGui", "true");
        System.setProperty("java.awt.headless", "true");
        MiniGameProvider.version = version;
        MiniGameProvider.gameJar = client;
        MiniGameProvider.gameDir = game;
        List<Path> parent = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            if (!entry.isEmpty()) parent.add(Paths.get(entry).toAbsolutePath().normalize());
        }
        MiniGameProvider.parentClassPath = parent;

        Knot knot = new Knot(EnvType.CLIENT);
        knot.init(new String[0]);
        FabricLoaderImpl loader = FabricLoaderImpl.INSTANCE;
        loader.prepareModInit(game, null);

        List<String> lines = new ArrayList<>();
        for (ModContainer mod : loader.getAllMods()) {
            lines.add(mod.getMetadata().getId() + " " + mod.getMetadata().getVersion().getFriendlyString());
        }

        int[] main = invoke(loader, "main", ModInitializer.class, ModInitializer::onInitialize, lines);
        boolean clientOn = clientEntrypointsEnabled(Paths.get(modsDir));
        int[] clientRun = {0, 0};
        if (clientOn) {
            clientRun = invoke(loader, "client", ClientModInitializer.class,
                    ClientModInitializer::onInitializeClient, lines);
        }

        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) >> 20;
        long maxMb = rt.maxMemory() >> 20;
        lines.add("summary main ok=" + main[0] + " failed=" + main[1]
                + (clientOn ? " client ok=" + clientRun[0] + " failed=" + clientRun[1] : " client off")
                + " heap=" + usedMb + "/" + maxMb + " MB, " + ((System.nanoTime() - began) / 1_000_000) + " ms");
        String ran = System.getProperty("horizon.hello.ran");
        lines.add("proof horizon_hello ran=" + (ran == null ? "no" : ran));
        return lines.toArray(new String[0]);
    }

    private static boolean clientEntrypointsEnabled(Path modsDir) {
        return Boolean.getBoolean("horizon.bridge.client") || Files.isRegularFile(modsDir.resolve(CLIENT_FLAG));
    }

    /**
     * Runs the {@code key} entrypoints one by one; a failure (any Throwable, including a missing
     * Minecraft class) is reported for that mod and does not stop the next one.
     *
     * @return {succeeded, failed}
     */
    private static <T> int[] invoke(FabricLoaderImpl loader, String key, Class<T> type,
            Consumer<? super T> call, List<String> lines) {
        List<EntrypointContainer<T>> containers;
        try {
            containers = loader.getEntrypointContainers(key, type);
        } catch (Throwable t) {
            lines.add("entrypoint " + key + " failed to resolve: " + describe(t));
            return new int[] {0, 1};
        }
        int ok = 0;
        int failed = 0;
        for (EntrypointContainer<T> container : containers) {
            String id = "?";
            try {
                id = container.getProvider().getMetadata().getId();
                call.accept(container.getEntrypoint());
                ok++;
                lines.add("entrypoint " + key + " ok " + id);
            } catch (Throwable t) {
                failed++;
                lines.add("entrypoint " + key + " failed " + id + ": " + describe(t));
            }
        }
        return new int[] {ok, failed};
    }

    private static String describe(Throwable t) {
        StringBuilder text = new StringBuilder();
        Throwable current = t;
        int depth = 0;
        while (current != null && depth < 6) {
            if (depth > 0) text.append("\ncaused by ");
            text.append(current);
            StackTraceElement[] frames = current.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, depth == 0 ? 6 : 12); i++) {
                text.append("\n    at ").append(frames[i]);
            }
            if (current.getCause() == current) break;
            current = current.getCause();
            depth++;
        }
        return text.toString();
    }
}

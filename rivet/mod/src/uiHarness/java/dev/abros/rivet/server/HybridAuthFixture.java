package dev.abros.rivet.server;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftSessionService;
import dev.abros.rivet.core.auth.AuthStore;
import dev.abros.rivet.core.auth.ServerIdentities;
import dev.abros.rivet.core.auth.AuthFactorVault;
import dev.abros.rivet.harness.HybridAuthData;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Only the external proof responder is synthetic; TLS, Auth sessions and database mutations are real. */
@EventBusSubscriber(modid="rivet")
public final class HybridAuthFixture {
    private static final AtomicInteger calls = new AtomicInteger();

    @SubscribeEvent public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        String scenario = System.getenv("RIVET_AUTH_HYBRID_CASE");
        if (scenario == null) return;
        if (!HybridAuthData.CASES.contains(scenario)) throw new IllegalStateException("Unknown hybrid fixture case");
        var server = event.getServer();
        if (!AuthServer.enabled() || !ServerDatabase.settings().text("auth.mode").equals("hybrid")
                || !ServerDatabase.settings().text("database.host").equals("127.0.0.1")
                || !ServerDatabase.settings().text("database.database").startsWith("rivet_")) {
            throw new IllegalStateException("An isolated hybrid test server is required");
        }
        CompletableFuture.runAsync(() -> {
            try {
                var auth = AuthServer.apiStore();
                if (auth.account(HybridAuthData.NAME) != null) throw new IllegalStateException("Hybrid fixture needs a new database");
                long now = System.currentTimeMillis();
                auth.register(HybridAuthData.NAME, HybridAuthData.ID.toString(), HybridAuthData.PASSWORD.toCharArray(), now);
                auth.linkOfficial(HybridAuthData.NAME, HybridAuthData.ID.toString(), HybridAuthData.OFFICIAL_ID.toString(), HybridAuthData.PASSWORD.toCharArray(), now + 1);
                if (scenario.equals("totp")) {
                    var database = ServerDatabase.get();
                    var vault = AuthFactorVault.open(net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("rivet"), database);
                    database.transaction(() -> {
                        try (var query = database.connection().prepareStatement("INSERT INTO auth_factors(account,secret,last_step) VALUES(?,?,-1)")) {
                            query.setString(1, HybridAuthData.ID.toString());
                            query.setString(2, vault.seal(HybridAuthData.ID.toString(), "totp", HybridAuthData.TOTP));
                            query.executeUpdate();
                        }
                        return null;
                    });
                }
                server.submit(() -> {
                    try {
                        var identities = AuthServer.class.getDeclaredField("identities");
                        identities.setAccessible(true);
                        ((ServerIdentities)identities.get(null)).remember(new AuthStore.Profile(HybridAuthData.NAME, HybridAuthData.ID, HybridAuthData.OFFICIAL_ID));
                        installResponder(server, auth, scenario);
                        System.out.println("RIVET_AUTH_HYBRID_READY case=" + scenario + " external=controlled-local");
                    } catch (Exception failure) { throw new IllegalStateException(failure); }
                }).get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                System.out.println("RIVET_AUTH_HYBRID_SERVER_FAILED");
                failure.printStackTrace();
                server.execute(() -> server.halt(false));
            }
        });
    }

    private static void installResponder(MinecraftServer server, AuthStore auth, String scenario) throws Exception {
        var field = MinecraftServer.class.getDeclaredField("services");
        field.setAccessible(true);
        var original = (Services)field.get(server);
        var responder = (MinecraftSessionService)Proxy.newProxyInstance(MinecraftSessionService.class.getClassLoader(),
                new Class<?>[]{MinecraftSessionService.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("hasJoinedServer")) {
                        try { return method.invoke(original.sessionService(), args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    }
                    if (!HybridAuthData.OFFICIAL_NAME.equals(args[0])) throw new IllegalStateException("Unexpected synthetic launcher name");
                    if (!(args[1] instanceof String digest) || !digest.matches("[a-f0-9]{40}")) throw new IllegalStateException("Missing purpose-bound production proof");
                    if (calls.getAndIncrement() == 0) {
                        System.out.println("RIVET_AUTH_HYBRID_PROOF_BARRIER case=" + scenario + " externalPending=true");
                        if (scenario.equals("provider-null")) return null;
                        if (scenario.equals("provider-failure")) throw new IllegalStateException("Controlled external provider unavailable");
                        if (scenario.equals("provider-name")) return profile(method.getReturnType(), "DifferentName");
                        if (scenario.equals("timeout-late")) {
                            waitIgnoringInterrupt(System.nanoTime() + TimeUnit.SECONDS.toNanos(12), null);
                            System.out.println("RIVET_AUTH_HYBRID_LATE_RETURNED timeout=true");
                        }
                        if (scenario.equals("reconnect")) {
                            var control = java.nio.file.Path.of(System.getenv("RIVET_AUTH_HYBRID_CONTROL"));
                            java.nio.file.Files.writeString(control.resolve("entered"), "entered");
                            waitIgnoringInterrupt(System.nanoTime() + TimeUnit.SECONDS.toNanos(30), control.resolve("release"));
                            System.out.println("RIVET_AUTH_HYBRID_LATE_RETURNED cancelled=true");
                            java.nio.file.Files.writeString(control.resolve("returned"), "returned");
                        }
                        if (Set.of("revoke", "block-unblock", "unlink", "reset").contains(scenario)) {
                        long before = auth.account(HybridAuthData.NAME).generation();
                        // A separate SQL writer crosses the external-proof barrier before its result returns.
                        CompletableFuture.runAsync(() -> {
                            try {
                                long now = System.currentTimeMillis();
                                if (scenario.equals("revoke")) auth.revoke(HybridAuthData.NAME, "all", now);
                                else if (scenario.equals("unlink")) auth.unlinkOfficial(HybridAuthData.NAME, HybridAuthData.ID.toString(), HybridAuthData.PASSWORD.toCharArray(), now);
                                else if (scenario.equals("reset")) auth.reset(HybridAuthData.NAME, HybridAuthData.ID.toString(), auth.invite("fixture", HybridAuthData.NAME, now), HybridAuthData.PASSWORD.toCharArray(), now + 1);
                                else {
                                    auth.block("fixture", HybridAuthData.NAME, true, now);
                                    auth.block("fixture", HybridAuthData.NAME, false, now + 1);
                                }
                            } catch (Exception failure) { throw new IllegalStateException(failure); }
                        }).get(5, TimeUnit.SECONDS);
                        var changed = auth.account(HybridAuthData.NAME);
                        if (changed.generation() <= before || changed.blocked() || !changed.uuid().equals(HybridAuthData.ID.toString())) {
                            throw new AssertionError("External proof barrier did not mutate generation while preserving current identity");
                        }
                        System.out.println("RIVET_AUTH_HYBRID_PROOF_BARRIER case=" + scenario + " generationChanged=true uuidPreserved=true");
                        }
                    }
                    // authlib ProfileResult is a public record; avoid depending on its package name in this fixture.
                    return profile(method.getReturnType(), HybridAuthData.OFFICIAL_NAME);
                });
        field.set(server, new Services(responder, original.servicesKeySet(), original.profileRepository(), original.profileCache()));
        if (server.getSessionService() != responder) throw new AssertionError("Controlled responder was not installed");
    }
    private static Object profile(Class<?> result, String name) throws Exception {
        return result.getConstructor(GameProfile.class, Set.class).newInstance(new GameProfile(HybridAuthData.OFFICIAL_ID, name), Set.of());
    }
    private static void waitIgnoringInterrupt(long deadline, java.nio.file.Path release) throws Exception {
        // Deliberately emulate an external provider which returns after interruption.
        while (System.nanoTime() < deadline && (release == null || !java.nio.file.Files.exists(release))) {
            try { Thread.sleep(10); } catch (InterruptedException ignored) { }
        }
        if (release != null && !java.nio.file.Files.exists(release)) throw new AssertionError("Reconnect did not release the original proof");
    }
}

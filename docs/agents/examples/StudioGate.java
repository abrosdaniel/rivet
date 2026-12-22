import dev.abros.rivet.api.IntegrationApi;
import dev.abros.rivet.api.RivetApi;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/** One instance per server. The add-on owns the ready flag and the lifetime of this registration. */
public final class StudioGate implements AutoCloseable {
    private final IntegrationApi services;

    private StudioGate(RivetApi api, String modId, BooleanSupplier ready) {
        services = api.integrations();
        try {
            services.register(IntegrationApi.STUDIO_SIGNAL, modId,
                (director, viewers, channel) -> channel == 7 && ready.getAsBoolean());
        } catch (RuntimeException failure) {
            services.close();
            throw failure;
        }
    }

    public static Optional<StudioGate> start(String modId, BooleanSupplier ready) {
        java.util.Objects.requireNonNull(ready);
        return RivetApi.connect(modId).map(api -> new StudioGate(api, modId, ready));
    }

    @Override public void close() {
        services.close();
    }
}

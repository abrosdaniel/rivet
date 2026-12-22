package dev.abros.rivet.core;

import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit menu registrations; envelope validation and rate admission stay at ingress. */
public final class MenuRoutes<C> {
    @FunctionalInterface public interface Handler<C> {
        void handle(C context, JsonObject request) throws Exception;
    }
    public interface Policy<C> {
        void module(C context, JsonObject request) throws Exception;
        void feature(C context, String feature) throws Exception;
        void permission(C context, String permission) throws Exception;
    }
    /** Empty permission denotes an authenticated player route, not anonymous access. */
    public record Route<C>(String action, String feature, String permission, Handler<C> handler) {
        public Route {
            Objects.requireNonNull(action); Objects.requireNonNull(feature);
            Objects.requireNonNull(permission); Objects.requireNonNull(handler);
            if (!MenuCommands.known(action) || feature.isBlank())
                throw new IllegalArgumentException("Unknown action or missing feature policy: " + action);
        }
    }

    private final Map<String, Route<C>> routes;
    private final Policy<C> policy;

    public MenuRoutes(Collection<Route<C>> entries, Policy<C> policy) {
        this.policy = Objects.requireNonNull(policy);
        var routes = new LinkedHashMap<String, Route<C>>();
        for (var entry : entries)
            if (routes.putIfAbsent(entry.action(), entry) != null)
                throw new IllegalArgumentException("Duplicate menu route: " + entry.action());
        this.routes = Map.copyOf(routes);
    }

    /** Unknown routes are delegated to the remaining legacy handlers during migration. */
    public boolean dispatch(C context, JsonObject request) throws Exception {
        var route = routes.get(Json.opt(request, "action", ""));
        if (route == null) return false;
        policy.module(context, request);
        policy.feature(context, route.feature());
        policy.permission(context, route.permission());
        route.handler().handle(context, request);
        return true;
    }
}

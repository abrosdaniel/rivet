package dev.abros.rivet.client;

import com.google.gson.JsonObject;
import dev.abros.rivet.core.MenuViewLease.Topic;

/** A visible view declares its own subscription; the transport has no screen-class registry. */
public interface MenuView {
    Topic menuTopic();
    void menuChanged(JsonObject hint);
}

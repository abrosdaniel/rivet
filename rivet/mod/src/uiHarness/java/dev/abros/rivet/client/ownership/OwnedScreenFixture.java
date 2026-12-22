package dev.abros.rivet.client.ownership;

import dev.abros.rivet.client.RivetUiScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Subpackage fixture: moving an owned screen must not change its rendering scope. */
public final class OwnedScreenFixture extends Screen implements RivetUiScreen {
    public OwnedScreenFixture() { super(Component.literal("Owned UI fixture")); }
}

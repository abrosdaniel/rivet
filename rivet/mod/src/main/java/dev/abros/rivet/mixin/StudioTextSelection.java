package dev.abros.rivet.mixin;

import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.MultilineTextField;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read the native selection without duplicating Minecraft's cursor and clipboard logic. */
@Mixin(MultiLineEditBox.class)
public interface StudioTextSelection {
    @Accessor("textField") MultilineTextField rivet$textField();
}

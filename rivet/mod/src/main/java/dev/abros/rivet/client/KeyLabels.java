package dev.abros.rivet.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/** GLFW letter tokens refer to the US layout, even when the active keyboard types Cyrillic. */
final class KeyLabels {
    private KeyLabels(){}
    static String letter(int code){
        return code>=GLFW.GLFW_KEY_A && code<=GLFW.GLFW_KEY_Z ? Character.toString((char)code) : "";
    }
    static String label(KeyMapping binding){
        var key=binding.getKey();
        if(key.getType()==InputConstants.Type.KEYSYM){
            String letter=letter(key.getValue());
            if(!letter.isEmpty())return binding.getKeyModifier().getCombinedName(key,()->Component.literal(letter)).getString();
        }
        return binding.getTranslatedKeyMessage().getString();
    }
}

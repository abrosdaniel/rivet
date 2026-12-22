package dev.abros.rivet.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PersistentEntitySectionManager.class)
public interface TradeEntitySectionsAccessor {
    @Accessor("sectionStorage") EntitySectionStorage<Entity> rivet$sections();
    @Accessor("permanentStorage") EntityPersistentStorage<Entity> rivet$storage();
}

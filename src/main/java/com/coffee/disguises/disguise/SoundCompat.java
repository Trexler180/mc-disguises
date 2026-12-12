package com.coffee.disguises.disguise;

import java.util.Optional;

import net.minecraft.core.Holder;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.animal.chicken.ChickenSoundVariants;
import net.minecraft.world.entity.animal.cow.CowSoundVariants;
import net.minecraft.world.entity.animal.feline.CatSoundVariants;
import net.minecraft.world.entity.animal.pig.PigSoundVariants;

final class SoundCompat {

    private SoundCompat() {
    }

    // 26.4 made every sound in a sound variant optional; a missing one means
    // "no sound", which callers already handle as null.
    //#if MC>=26.4
    private static SoundEvent resolve(Optional<Holder<SoundEvent>> sound) {
        return sound.map(Holder::value).orElse(null);
    }
    //#else
    //$$ private static SoundEvent resolve(Holder<SoundEvent> sound) {
    //$$     return sound.value();
    //$$ }
    //#endif

    static SoundEvent catAmbientSound() {
        return resolve(SoundEvents.CAT_SOUNDS.get(CatSoundVariants.SoundSet.CLASSIC).adultSounds().ambientSound());
    }

    static SoundEvent catHurtSound() {
        return resolve(SoundEvents.CAT_SOUNDS.get(CatSoundVariants.SoundSet.CLASSIC).adultSounds().hurtSound());
    }

    static SoundEvent catDeathSound() {
        return resolve(SoundEvents.CAT_SOUNDS.get(CatSoundVariants.SoundSet.CLASSIC).adultSounds().deathSound());
    }

    static SoundEvent chickenAmbientSound() {
        return resolve(SoundEvents.CHICKEN_SOUNDS.get(ChickenSoundVariants.SoundSet.CLASSIC).adultSounds().ambientSound());
    }

    static SoundEvent chickenHurtSound() {
        return resolve(SoundEvents.CHICKEN_SOUNDS.get(ChickenSoundVariants.SoundSet.CLASSIC).adultSounds().hurtSound());
    }

    static SoundEvent chickenDeathSound() {
        return resolve(SoundEvents.CHICKEN_SOUNDS.get(ChickenSoundVariants.SoundSet.CLASSIC).adultSounds().deathSound());
    }

    static SoundEvent cowAmbientSound() {
        return resolve(SoundEvents.COW_SOUNDS.get(CowSoundVariants.SoundSet.CLASSIC).ambientSound());
    }

    static SoundEvent cowHurtSound() {
        return resolve(SoundEvents.COW_SOUNDS.get(CowSoundVariants.SoundSet.CLASSIC).hurtSound());
    }

    static SoundEvent cowDeathSound() {
        return resolve(SoundEvents.COW_SOUNDS.get(CowSoundVariants.SoundSet.CLASSIC).deathSound());
    }

    static SoundEvent pigAmbientSound() {
        return resolve(SoundEvents.PIG_SOUNDS.get(PigSoundVariants.SoundSet.CLASSIC).adultSounds().ambientSound());
    }

    static SoundEvent pigHurtSound() {
        return resolve(SoundEvents.PIG_SOUNDS.get(PigSoundVariants.SoundSet.CLASSIC).adultSounds().hurtSound());
    }

    static SoundEvent pigDeathSound() {
        return resolve(SoundEvents.PIG_SOUNDS.get(PigSoundVariants.SoundSet.CLASSIC).adultSounds().deathSound());
    }
}

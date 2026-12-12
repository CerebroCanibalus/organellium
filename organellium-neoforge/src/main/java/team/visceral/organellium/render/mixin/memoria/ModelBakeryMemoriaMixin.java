// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// SUELTA LOS INTERMEDIOS DEL HORNEADO (ver `ModelBakeryLimpieza` y `ModelManagerMemoriaMixin`).
//
// La regla de la casa es no retener lo que ya no se lee: `ModelManager` conserva el bakery para su
// API publica, pero los caches internos (modelos JSON crudos, no-horneados, por MRL y el cache de
// horneado) solo sirven DURANTE la carga. En un modpack son cientos de MB quietos toda la sesion.
// No se tocan `bakedTopLevelModels` (es el registro de modelos) ni `modelGroups` (se usa en juego).
//
// Vive en `memoria/` y no en `model/` a proposito: el arbol `model/` es camino GL y se apaga con el
// backend Vulkan; esto no tiene nada que ver con el backend. (o_-)
package team.visceral.organellium.render.mixin.memoria;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.client.resources.model.UnbakedModel;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import team.visceral.organellium.render.model.ModelBakeryLimpieza;

@Mixin(ModelBakery.class)
public abstract class ModelBakeryMemoriaMixin implements ModelBakeryLimpieza {

    /** Kill-switch: -Dorganellium.memoria.recursos.dinamicos=false conserva los intermedios. (o_-) */
    @Unique
    private static final boolean ORGANELLIUM_RECURSOS_DINAMICOS = Boolean.parseBoolean(
            System.getProperty("organellium.memoria.recursos.dinamicos", "true"));

    // Los descriptores son Map/Set a secas: los genericos no viajan en el .class, asi que se
    // sombrean con tipos borrados y no hace falta nombrar las clases privadas del bakery.
    // `@Mutable`: `modelResources` llega como `Collectors.toUnmodifiableMap` (un clear() revienta
    // con UnsupportedOperationException, medido 12-12), asi que se SUELTA la referencia en vez de
    // vaciar el mapa. Despues del horneado nadie los vuelve a leer. (o_-)
    @Shadow @Final @Mutable private Map<ResourceLocation, UnbakedModel> modelResources;
    @Shadow @Final @Mutable private Map<ResourceLocation, UnbakedModel> unbakedCache;
    @Shadow @Final @Mutable private Map<Object, UnbakedModel> topLevelModels;
    @Shadow @Final @Mutable Map<Object, BakedModel> bakedCache;
    @Shadow @Final @Mutable private Set<ResourceLocation> loadingStack;

    @Override
    @Unique
    public void organellium$limpiarCaches() {
        if (!ORGANELLIUM_RECURSOS_DINAMICOS) {
            return;
        }
        int crudos = this.modelResources.size();
        int sinHornear = this.unbakedCache.size();
        int porMrl = this.topLevelModels.size();
        int horneados = this.bakedCache.size();
        this.modelResources = Collections.emptyMap();
        this.unbakedCache = Collections.emptyMap();
        this.topLevelModels = Collections.emptyMap();
        this.bakedCache = Collections.emptyMap();
        this.loadingStack = Collections.emptySet();
        Initializer.LOGGER.info(
                "[memoria] ModelBakery: soltados {} modelos JSON, {} sin hornear, {} por MRL y {} del cache de horneado",
                crudos, sinHornear, porMrl, horneados);
    }
}

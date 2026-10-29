// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.gpu;

import com.mojang.datafixers.util.Either;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.HolderGetter;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;

import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * [DELTA] V2 - UN HOLDER DE BIOMA DE MENTIRA (solo para las puertas de OCEANOS PROFUNDOS).
 *
 * <p>POR QUE EXISTE: los tests necesitan un {@code Holder<Biome>} que responda los tags a
 * PROPOSITO (todo el mundo oceanico / mitad y mitad), sin depender de que el bootstrap del test
 * haya atado los tags del datapack. La identidad es la {@code ResourceKey} (misma comparacion que
 * el {@code Holder.Reference} de Neo), el valor es el bioma REAL del registro cuando el llamador
 * lo puede resolver, y las tablas de reglas consumen {@code value()} en {@code frio} => nunca se
 * construye uno con valor null si va a pasar por las reglas.
 *
 * <p>LO QUE NO SABE: nada. es() responde SOLO a su lista de tags; el resto falso. (.u.)
 */
final class BiomaFalso implements Holder<Biome> {

    private final Biome valor;
    private final ResourceKey<Biome> clave;
    private final Set<TagKey<Biome>> tags;

    BiomaFalso(Biome valor, ResourceKey<Biome> clave, Set<TagKey<Biome>> tags) {
        this.valor = valor;
        this.clave = clave;
        this.tags = tags;
    }

    static BiomaFalso de(HolderGetter<Biome> lookup, ResourceKey<Biome> clave,
                         Set<TagKey<Biome>> tags) {
        return new BiomaFalso(lookup.getOrThrow(clave).value(), clave, tags);
    }

    static BiomaFalso sinValor(ResourceKey<Biome> clave, Set<TagKey<Biome>> tags) {
        return new BiomaFalso(null, clave, tags);
    }

    @Override
    public Biome value() {
        if (this.valor == null) {
            throw new IllegalStateException("BiomaFalso sin valor para " + this.clave);
        }
        return this.valor;
    }

    @Override
    public boolean isBound() {
        return this.valor != null;
    }

    @Override
    public boolean is(ResourceLocation id) {
        return this.clave.location().equals(id);
    }

    @Override
    public boolean is(ResourceKey<Biome> key) {
        return this.clave == key;
    }

    @Override
    public boolean is(Predicate<ResourceKey<Biome>> predicate) {
        return predicate.test(this.clave);
    }

    @Override
    public boolean is(TagKey<Biome> tag) {
        return this.tags.contains(tag);
    }

    @Override
    @Deprecated
    public boolean is(Holder<Biome> holder) {
        return holder.is(this.clave);
    }

    @Override
    public Stream<TagKey<Biome>> tags() {
        return this.tags.stream();
    }

    @Override
    public Either<ResourceKey<Biome>, Biome> unwrap() {
        return Either.left(this.clave);
    }

    @Override
    public Optional<ResourceKey<Biome>> unwrapKey() {
        return Optional.of(this.clave);
    }

    @Override
    public Holder.Kind kind() {
        return Holder.Kind.REFERENCE;
    }

    @Override
    public boolean canSerializeIn(HolderOwner<Biome> owner) {
        return true;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof Holder<?> h && h.kind() == Kind.REFERENCE
                && h.unwrapKey().map(k -> k == this.clave).orElse(false);
    }

    @Override
    public int hashCode() {
        return this.clave.hashCode();
    }

    @Override
    public String toString() {
        return "BiomaFalso{" + this.clave + ", tags=" + this.tags + "}";
    }
}

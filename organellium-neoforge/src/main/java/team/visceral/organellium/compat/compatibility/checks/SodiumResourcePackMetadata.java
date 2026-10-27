// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/compatibility/checks/SodiumResourcePackMetadata.java
// Organellium module: neoforge
package team.visceral.organellium.compat.compatibility.checks;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;
import net.minecraft.server.packs.metadata.MetadataSectionType;

import java.util.List;

/**
 * Reads additional metadata for Sodium from a resource pack's `pack.mcmeta` file. This allows the
 * resource pack author to specify which shaders from their pack are not usable with Sodium, but that
 * the author is aware of and is fine with being ignored.
 */
public record SodiumResourcePackMetadata(List<String> ignoredShaders) {
    public static final Codec<SodiumResourcePackMetadata> CODEC = RecordCodecBuilder.create((instance) ->
            instance.group(Codec.STRING.listOf().fieldOf("ignored_shaders")
                    .forGetter(SodiumResourcePackMetadata::ignoredShaders))
                    .apply(instance, SodiumResourcePackMetadata::new)
    );
    public static final MetadataSectionType<SodiumResourcePackMetadata> SERIALIZER =
            MetadataSectionType.fromCodec("sodium", CODEC);
}

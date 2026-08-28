// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/world/BiomeSeedProvider.java
// Organellium module: neoforge
package team.visceral.organellium.impl.world;

import net.minecraft.client.multiplayer.ClientLevel;

public interface BiomeSeedProvider {
    static long getBiomeSeed(ClientLevel world) {
        return ((BiomeSeedProvider) world).sodium$getBiomeSeed();
    }

    long sodium$getBiomeSeed();
}

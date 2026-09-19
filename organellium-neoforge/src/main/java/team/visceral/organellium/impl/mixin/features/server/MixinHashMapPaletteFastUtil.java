// [DELTA] Organellium (2026-09-19) - Module: neoforge - FASE C real
//
// REGLA #17: REEMPLAZAR, no interceptar.
// @Overwrite de TODOS los metodos de HashMapPalette para usar
// Reference2IntOpenHashMap (FastUtil) en vez de CrudeIncrementalIntIdentityHashBiMap.
// La implementacion vanilla NO se usa — el FastUtil map ES la fuente de verdad.
//
// Patron C2ME/Lithium (LithiumHashPalette). Win: idFor() O(1) con mejor hash
// mixing (evita el `%` de vanilla) y FAST_LOAD_FACTOR (0.5 vs 0.8) -> menos
// rehashes.
//
// Kill switch: -Dorganellium.cyt.lithiumPalette=true (default OFF).
// Con OFF, todos los @Overwrite delegan a la implementacion vanilla (via @Shadow
// de los fields y reproduccion de la logica original).

package team.visceral.organellium.impl.mixin.features.server;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.util.CrudeIncrementalIntIdentityHashBiMap;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import static it.unimi.dsi.fastutil.Hash.FAST_LOAD_FACTOR;

@Mixin(HashMapPalette.class)
public abstract class MixinHashMapPaletteFastUtil<T> implements Palette<T> {

    @Shadow @Final private IdMap<T> registry;
    @Shadow @Final private CrudeIncrementalIntIdentityHashBiMap<T> values;
    @Shadow @Final private PaletteResize<T> resizeHandler;
    @Shadow @Final private int bits;

    // ---- Estado FastUtil (reemplaza la logica de `values`) ----
    @Unique private Reference2IntOpenHashMap<T> organellium$table;
    @Unique private T[] organellium$entries;
    @Unique private int organellium$size;

    /** Inicializa el estado FastUtil migrando las entries existentes del BiMap vanilla. */
    @Unique
    private void organellium$ensureInit() {
        if (this.organellium$table != null) return;
        int capacity = Math.max(1, 1 << this.bits);
        this.organellium$table = new Reference2IntOpenHashMap<>(capacity, FAST_LOAD_FACTOR);
        this.organellium$table.defaultReturnValue(-1);
        this.organellium$entries = (T[]) new Object[capacity];
        this.organellium$size = 0;
        // Migrar entries del BiMap vanilla (pobladas por el ctor con List).
        int vanillaSize = this.values.size();
        for (int i = 0; i < vanillaSize; i++) {
            T v = this.values.byId(i);
            if (v != null) {
                organellium$addEntry(v);
            }
        }
    }

    @Unique
    private int organellium$addEntry(T obj) {
        int nextId = this.organellium$size;
        if (nextId >= this.organellium$entries.length) {
            this.organellium$entries = Arrays.copyOf(this.organellium$entries,
                    HashCommon.nextPowerOfTwo(nextId + 1));
        }
        this.organellium$table.put(obj, nextId);
        this.organellium$entries[nextId] = obj;
        this.organellium$size++;
        return nextId;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil Reference2IntOpenHashMap.
     */
    @Overwrite
    public int idFor(T obj) {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            int i = this.values.getId(obj);
            if (i == -1) {
                i = this.values.add(obj);
                if (i >= 1 << this.bits) {
                    i = this.resizeHandler.onResize(this.bits + 1, obj);
                }
            }
            return i;
        }
        organellium$ensureInit();
        int id = this.organellium$table.getInt(obj);
        if (id == -1) {
            id = organellium$addEntry(obj);
            if (id >= 1 << this.bits) {
                id = this.resizeHandler.onResize(this.bits + 1, obj);
            }
        }
        return id;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public boolean maybeHas(Predicate<T> predicate) {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            for (int i = 0; i < this.getSize(); i++) {
                if (predicate.test(this.values.byId(i))) return true;
            }
            return false;
        }
        organellium$ensureInit();
        for (int i = 0; i < this.organellium$size; i++) {
            if (predicate.test(this.organellium$entries[i])) return true;
        }
        return false;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public T valueFor(int id) {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            T t = this.values.byId(id);
            if (t == null) throw new net.minecraft.world.level.chunk.MissingPaletteEntryException(id);
            return t;
        }
        organellium$ensureInit();
        T entry = null;
        if (id >= 0 && id < this.organellium$entries.length) {
            entry = this.organellium$entries[id];
        }
        if (entry == null) throw new net.minecraft.world.level.chunk.MissingPaletteEntryException(id);
        return entry;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public void read(FriendlyByteBuf buf) {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            this.values.clear();
            int i = buf.readVarInt();
            for (int j = 0; j < i; j++) {
                this.values.add(this.registry.byIdOrThrow(buf.readVarInt()));
            }
            return;
        }
        organellium$ensureInit();
        // Limpiar estado FastUtil.
        this.organellium$table.clear();
        Arrays.fill(this.organellium$entries, null);
        this.organellium$size = 0;
        int entryCount = buf.readVarInt();
        for (int i = 0; i < entryCount; i++) {
            organellium$addEntry(this.registry.byIdOrThrow(buf.readVarInt()));
        }
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public void write(FriendlyByteBuf buf) {
        int size = this.getSize();
        buf.writeVarInt(size);
        for (int i = 0; i < size; i++) {
            buf.writeVarInt(this.registry.getId(this.valueFor(i)));
        }
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public int getSerializedSize() {
        int size = VarInt.getByteSize(this.getSize());
        for (int i = 0; i < this.getSize(); i++) {
            size += VarInt.getByteSize(this.registry.getId(this.valueFor(i)));
        }
        return size;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public List<T> getEntries() {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            ArrayList<T> arraylist = new ArrayList<>();
            this.values.iterator().forEachRemaining(arraylist::add);
            return arraylist;
        }
        organellium$ensureInit();
        ArrayList<T> list = new ArrayList<>(this.organellium$size);
        for (int i = 0; i < this.organellium$size; i++) {
            list.add(this.organellium$entries[i]);
        }
        return list;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public int getSize() {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            return this.values.size();
        }
        organellium$ensureInit();
        return this.organellium$size;
    }

    /**
     * @author Organellium
     * @reason Reemplazo completo con FastUtil.
     */
    @Overwrite
    public Palette<T> copy() {
        if (!team.visceral.organellium.impl.server.EngineConfig.lithiumPalette()) {
            // Constructor publico con List (el de BiMap es private).
            return new HashMapPalette<T>(this.registry, this.bits, this.resizeHandler, this.getEntries());
        }
        organellium$ensureInit();
        // Crear nueva palette y llenarla via idFor publico (que lazy-inicializa
        // su propio estado FastUtil). Sin acceso cross-instance a @Unique.
        HashMapPalette<T> copy = new HashMapPalette<T>(this.registry, this.bits, this.resizeHandler);
        for (int i = 0; i < this.organellium$size; i++) {
            copy.idFor(this.organellium$entries[i]);
        }
        return copy;
    }
}

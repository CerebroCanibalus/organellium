// [DELTA] S5-V (2026-11-23): LA PUERTA DE LA AUTORIDAD DE LOS DATOS. (⌒‿⌒)
//
// El defecto que cierra: "el bloom traspasa bloques, sobre todo cuando estan cargando las luces".
// La causa son DOS slots reciclados (rejilla de ocupacion y registro de emisores) que el shader leia
// como "aire". Aqui se prueba el contrato de `ValidezSlots` y se comprueba que los TRES shaders que
// lo consumen dicen los mismos numeros (landmine 175: el mismo bit en dos sitios es dos decisiones).
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;

class ValidezSlotsTest {

    /** 8.000 slots x 4 B = 32 KB. Si alguien lo agranda sin querer, se entera aqui. */
    @Test
    void laMascaraSonCuatroBytesPorSlot() {
        assertEquals(VoxelOccupancyBuffer.SLOTS * Integer.BYTES, ValidezSlots.BYTES);
        assertEquals(32_000, ValidezSlots.BYTES, "BOX=20 => 8.000 slots => 32 KB");
    }

    /** Marcar enciende SOLO su bit; limpiar apaga SOLO ese bit. (o_-) */
    @Test
    void marcarYLimpiarNoSePisan() {
        ValidezSlots.reiniciar();
        int slot = 1234;
        ValidezSlots.marcar(slot, ValidezSlots.BIT_OCUPACION);
        assertTrue((ValidezSlots.bits(slot) & ValidezSlots.BIT_OCUPACION) != 0);
        assertFalse((ValidezSlots.bits(slot) & ValidezSlots.BIT_EMISORES) != 0);

        ValidezSlots.marcar(slot, ValidezSlots.BIT_EMISORES);
        assertTrue((ValidezSlots.bits(slot) & ValidezSlots.BIT_EMISORES) != 0);

        ValidezSlots.limpiar(slot, ValidezSlots.BIT_OCUPACION);
        assertFalse((ValidezSlots.bits(slot) & ValidezSlots.BIT_OCUPACION) != 0);
        assertTrue((ValidezSlots.bits(slot) & ValidezSlots.BIT_EMISORES) != 0);
        ValidezSlots.reiniciar();
    }

    /**
     * `stats()` CUENTA EL STAGING, NO EL ULTIMO RECALCULO.
     *
     * <p>MEDIDO en `dinamica-c1`: la linea publicaba `ocupacion=6460` congelado porque el contador
     * solo se actualizaba en `recalcular`, mientras el barrido seguia marcando. El numero que se
     * publica tiene que ser el estado, no la ultima foto. (x_x)</p>
     */
    @Test
    void statsCuentaElStagingYNoElUltimoRecalculo() {
        ValidezSlots.reiniciar();
        ValidezSlots.marcar(7, ValidezSlots.BIT_OCUPACION);
        ValidezSlots.marcar(9, ValidezSlots.BIT_EMISORES);
        String s = ValidezSlots.stats();
        assertTrue(s.contains("ocupacion=1"), s);
        assertTrue(s.contains("emisores=1"), s);
        ValidezSlots.reiniciar();
    }

    /**
     * SIN SELLOS, TODO ES DUDA. Es el arranque y el cambio de mundo: hasta que el barrido escribe,
     * el shader tiene que tratar los slots como OPACOS, no como aire. (x_x)
     */
    @Test
    void sinSellosNoHayNingunSlotValido() {
        // El cambio de mundo de verdad reinicia LOS DOS duenos (ReseteoNivel); aqui igual, o los
        // sellos de emisores de otro test dejan un slot "valido" que no lo es. (x_x)
        SectionEmitters.reiniciarMundo();
        VoxelOccupancyBuffer.reiniciarMundo();
        VoxelOccupancyBuffer.ensureAnchor(0, 0, 0);
        ValidezSlots.recalcular(VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                VoxelOccupancyBuffer.originSz());
        for (int slot = 0; slot < ValidezSlots.SLOTS; slot++) {
            assertEquals(0, ValidezSlots.bits(slot),
                    "el slot " + slot + " no tiene sello y sin embargo se declara valido");
        }
    }

    /**
     * LOS TRES CONSUMIDORES DICEN LOS MISMOS BITS. `orgSlotValido(slot, 1u)` es ocupacion y
     * `2u` emisores: si el Java cambia los bits y el shader no, la mascara se lee al reves.
     */
    @Test
    void losBitsCoincidenConLosShaders() {
        assertEquals(1, ValidezSlots.BIT_OCUPACION);
        assertEquals(2, ValidezSlots.BIT_EMISORES);

        String occlusion = leer("include/organellium_occlusion.glsl");
        assertTrue(occlusion.contains("if (!orgSlotValido(slot, 1u))"),
                "la opacidad estricta tiene que preguntar por el bit 1 (ocupacion)");

        String bloom = leer("basic/bloom_list/bloom_list.csh");
        assertTrue(bloom.contains("#define ORG_VALIDEZ_BINDING 3"),
                "bloom_list usa el binding 3 (0..2 ya estaban)");
        assertTrue(bloom.contains("#define ORG_OPACO_SIN_DATO"),
                "el bloom tiene que cortar el rayo en la duda");
        assertTrue(bloom.contains("orgSlotValido(int(s), 2u)"),
                "el bloom no puede leer emisores de un slot ajeno");

        String bake = leer("basic/field_bake/field_bake.csh");
        // [DELTA] S5-V34 (2026-11-24): EL HORNEADO YA NO ES CONSUMIDOR DE LA VALIDEZ. Lo era (binding
        // 5) y esa puerta solo podia RESTAR luz en silencio: el sello de Java ya impide encolar una
        // seccion cuyo dato es de otra. Se comprueba que NO la declara, y ademas que no queda el
        // define huerfano (declarado y sin usar => glslang lo ELIMINA del SPIR-V y el numero de
        // descriptores deja de cuadrar con el bind de Java: pipeline sin crear, campo muerto sin log).
        assertFalse(bake.contains("#define ORG_VALIDEZ"),
                "el horneado no declara el bloque de validez: si lo declara y no lo usa, la reflexion"
                        + " del pipeline no cuadra con el bind de Java");
        assertFalse(bake.contains("orgSlotValido"),
                "el horneado no lee la validez de un slot: esa puerta restaba luz sin contador");
        assertFalse(bake.contains("#define ORG_OPACO_SIN_DATO"),
                "el horneado NO usa la opacidad estricta: se quedaria negro sin rehornearse");

        String splat = leer("basic/field_splat/field_splat.csh");
        assertTrue(splat.contains("#define ORG_VALIDEZ_BINDING 9"),
                "field_splat usa el binding 9 (0..8 ya estaban)");
        assertTrue(splat.contains("#define ORG_OPACO_SIN_DATO"),
                "la antorcha en la mano tampoco puede atravesar una duda");
    }

    private static String leer(String rel) {
        Path p = Paths.get("src/main/resources/assets/vulkanmod/shaders").resolve(rel);
        try {
            return Files.readString(p);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer " + rel, e);
        }
    }
}

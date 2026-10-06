// [DELTA] Ribosoma Fase 1 (ADR 0011): OreFeature.doPlace portado a Rust.
//
// Port fiel de vanilla 1.21.1 OreFeature.doPlace lineas 90-167 (prune de
// nodos + esfera con bitset + ensureCanWrite + tests de tag + writes).
// El node-gen (lineas 71-88) consume RNG y lo replica Java en su mirror;
// Rust NO dibuja ningun random. Los tests de tag usan bitsets exportados
// por Java (TagMatchTest = state.is(tag), puro). Gate: paridad por fase.

/// Bits por tabla: (block_count + 63) / 64.
#[inline]
fn words_for(block_count: i32) -> usize {
    ((block_count as usize) + 63) / 64
}

#[inline]
fn tag_matches(table: *const u64, block_id: i32) -> bool {
    if block_id < 0 {
        return false;
    }
    let idx = block_id as usize;
    unsafe { (table.add(idx >> 6).read() >> (idx & 63)) & 1 == 1 }
}

/// OreFeature.doPlace en Rust.
///
/// * `nodes` - `[x, y, z, radius] * node_count` (post node-gen de vanilla,
///   pre-prune). `radius = -1` marca podado (se poda aqui igual que vanilla).
/// * devuelve la cantidad de writes (0..=out_cap) o -1 en error.
///
/// # Safety
/// Punteros validos y tamano suficiente garantizados por el caller Java.
#[no_mangle]
pub unsafe extern "C" fn ribosome_ore_do_place(
    node_count: i32,
    nodes: *const f64,
    min_x: i32,
    min_y: i32,
    min_z: i32,
    ext_x: i32,
    ext_h: i32,
    center_cx: i32,
    center_cz: i32,
    write_radius: i32,
    y_min: i32,
    y_max: i32,
    upgrading: i32,
    gen_y_min: i32,
    gen_y_max: i32,
    target_count: i32,
    tag_tables: *const *const u64,
    block_count: i32,
    read_states: Option<extern "C" fn(i32, *const i32, *mut i32) -> i32>,
    out_writes: *mut i32,
    out_cap: i32,
) -> i32 {
    if nodes.is_null()
        || tag_tables.is_null()
        || out_writes.is_null()
        || node_count <= 0
        || node_count > 1024
        || target_count <= 0
        || ext_x <= 0
        || ext_h <= 0
        || out_cap <= 0
    {
        return -1;
    }
    let Some(read) = read_states else {
        return -1;
    };

    // --- Copia de nodos (repr identico a vanilla: 4 doubles por nodo) ---
    let n = node_count as usize;
    let mut ad = vec![0.0f64; n * 4];
    std::ptr::copy_nonoverlapping(nodes, ad.as_mut_ptr(), n * 4);

    // --- Prune (vanilla lineas 90-108, exacto) ---
    for l3 in 0..n {
        if !(ad[l3 * 4 + 3] <= 0.0) {
            for i4 in (l3 + 1)..n {
                if !(ad[i4 * 4 + 3] <= 0.0) {
                    let d8 = ad[l3 * 4 + 0] - ad[i4 * 4 + 0];
                    let d10 = ad[l3 * 4 + 1] - ad[i4 * 4 + 1];
                    let d12 = ad[l3 * 4 + 2] - ad[i4 * 4 + 2];
                    let d14 = ad[l3 * 4 + 3] - ad[i4 * 4 + 3];
                    if d14 * d14 > d8 * d8 + d10 * d10 + d12 * d12 {
                        if d14 > 0.0 {
                            ad[i4 * 4 + 3] = -1.0;
                        } else {
                            ad[l3 * 4 + 3] = -1.0;
                        }
                    }
                }
            }
        }
    }

    // --- Bitset de posiciones visitadas (vanilla: j1*k1*j1 bits) ---
    let bit_bits = (ext_x as usize).saturating_mul(ext_h as usize).saturating_mul(ext_x as usize);
    if bit_bits == 0 || bit_bits > (1 << 22) {
        return -1;
    }
    let bit_words = (bit_bits + 63) / 64;
    let mut visited = vec![0u64; bit_words];

    // --- Recoleccion de candidatos (orden identico a vanilla) ---
    let mut cand: Vec<i32> = Vec::with_capacity(64);
    for j4 in 0..n {
        let d9 = ad[j4 * 4 + 3];
        if !(d9 < 0.0) {
            let d11 = ad[j4 * 4 + 0];
            let d13 = ad[j4 * 4 + 1];
            let d15 = ad[j4 * 4 + 2];
            let k4 = ((d11 - d9).floor() as i32).max(min_x);
            let lo_y = ((d13 - d9).floor() as i32).max(min_y);
            let lo_z = ((d15 - d9).floor() as i32).max(min_z);
            let hi_x = ((d11 + d9).floor() as i32).max(k4);
            let hi_y = ((d13 + d9).floor() as i32).max(lo_y);
            let hi_z = ((d15 + d9).floor() as i32).max(lo_z);

            let mut i2 = k4;
            while i2 <= hi_x {
                let d5 = (i2 as f64 + 0.5 - d11) / d9;
                if d5 * d5 < 1.0 {
                    let mut j2 = lo_y;
                    while j2 <= hi_y {
                        let d6 = (j2 as f64 + 0.5 - d13) / d9;
                        if d5 * d5 + d6 * d6 < 1.0 {
                            let mut k2 = lo_z;
                            while k2 <= hi_z {
                                let d7 = (k2 as f64 + 0.5 - d15) / d9;
                                if d5 * d5 + d6 * d6 + d7 * d7 < 1.0
                                    && !(j2 < y_min || j2 >= y_max)
                                {
                                    let l2 = (i2 - min_x)
                                        + (j2 - min_y) * ext_x
                                        + (k2 - min_z) * ext_x * ext_h;
                                    if l2 >= 0 && (l2 as usize) < bit_bits {
                                        let w = (l2 as usize) >> 6;
                                        let m = 1u64 << ((l2 as usize) & 63);
                                        if visited[w] & m == 0 {
                                            visited[w] |= m;
                                            // ensureCanWrite (WorldGenRegion:244)
                                            let ccx = i2 >> 4;
                                            let ccz = k2 >> 4;
                                            let dcx = (center_cx - ccx).abs();
                                            let dcz = (center_cz - ccz).abs();
                                            let mut can = dcx <= write_radius && dcz <= write_radius;
                                            if can && upgrading != 0 && (j2 < gen_y_min || j2 >= gen_y_max)
                                            {
                                                can = false;
                                            }
                                            if can {
                                                cand.push(i2);
                                                cand.push(j2);
                                                cand.push(k2);
                                            }
                                        }
                                    }
                                }
                                k2 += 1;
                            }
                        }
                        j2 += 1;
                    }
                }
                i2 += 1;
            }
        }
    }

    if cand.is_empty() {
        return 0;
    }

    // --- Lecturas batcheadas via upcall a Java (BulkSectionAccess vivo) ---
    let count = (cand.len() / 3) as i32;
    let mut ids = vec![-1i32; count as usize];
    if read(count, cand.as_ptr(), ids.as_mut_ptr()) < 0 {
        return -1;
    }

    // --- Tests de tag + writes (vanilla: por target, break al primero) ---
    let mut wc = 0i32;
    let tables = std::slice::from_raw_parts(tag_tables, target_count as usize);
    for idx in 0..count as usize {
        let block_id = ids[idx];
        if block_id < 0 {
            continue; // seccion null / fuera de altura: vanilla saltea
        }
        for t in 0..target_count as usize {
            if tag_matches(tables[t], block_id) {
                if wc >= out_cap {
                    return -1;
                }
                let base = wc as usize * 4;
                out_writes.add(base).write(cand[idx * 3]);
                out_writes.add(base + 1).write(cand[idx * 3 + 1]);
                out_writes.add(base + 2).write(cand[idx * 3 + 2]);
                out_writes.add(base + 3).write(t as i32);
                wc += 1;
                break;
            }
        }
    }
    wc
}

#[cfg(test)]
mod tests {
    use super::*;

    // states: 0 = piedra (match), 1 = aire (no match), 2 = otro.
    fn stone_tables() -> Vec<u64> {
        // bit 0 set = id 0 matchea
        vec![0b01]
    }

    extern "C" fn read_all_stone(_n: i32, _pos: *const i32, out: *mut i32) -> i32 {
        unsafe {
            for i in 0..1 {
                out.add(i).write(0);
            }
        }
        0
    }

    #[test]
    fn single_node_writes_sphere_core() {
        // Nodo unitario en (0, 0, 0) con radio 2.0; bounds amplios.
        let nodes = [0.0f64, 0.0, 0.0, 2.0];
        let table = stone_tables();
        let tables: [*const u64; 1] = [table.as_ptr()];
        let mut out = [0i32; 4096];
        let writes = unsafe {
            ribosome_ore_do_place(
                1,
                nodes.as_ptr(),
                -16, -64, -16, // min corners (ext)
                64,
                64,
                0,
                0,
                1, // center chunk 0,0 radius 1
                -64,
                320,
                0, // y range, no upgrading
                -64,
                320,
                1,
                tables.as_ptr(),
                64,
                Some(read_all_stone),
                out.as_mut_ptr(),
                4096,
            )
        };
        assert!(writes > 0, "esperaba writes > 0, got {writes}");
        // Simetria: el esfera alrededor de (0.5,0.5,0.5) centrada en 0
        // debe ser roughly la misma cantidad que una esfera de radio 2.
        assert!(writes < 120, "esfera r=2 no puede tener >120 writes: {writes}");
        // Todos los writes en el rango del bitset/min bounds.
        for i in 0..writes as usize {
            let x = out[i * 4];
            let y = out[i * 4 + 1];
            let z = out[i * 4 + 2];
            assert!(x >= -16 && x < 48, "x fuera: {x}");
            assert!(y >= -64 && y < 320, "y fuera: {y}");
            assert!(z >= -16 && z < 48, "z fuera: {z}");
        }
    }

    #[test]
    fn far_chunk_candidates_are_dropped() {
        // Centro en chunk (50,50) con radius 1: candidates en x~0 quedan fuera.
        let nodes = [0.0f64, 0.0, 0.0, 2.0];
        let table = stone_tables();
        let tables: [*const u64; 1] = [table.as_ptr()];
        let mut out = [0i32; 256];
        let writes = unsafe {
            ribosome_ore_do_place(
                1,
                nodes.as_ptr(),
                -16,
                -64,
                -16,
                64,
                64,
                50,
                50,
                1,
                -64,
                320,
                0,
                -64,
                320,
                1,
                tables.as_ptr(),
                64,
                Some(read_all_stone),
                out.as_mut_ptr(),
                256,
            )
        };
        assert_eq!(writes, 0, "candidates en chunk lejano deben descartarse");
    }
}

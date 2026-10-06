// Ferrumius - Surface rules compiler to Rust bytecode
// Fase 1: Parser de RuleSource

mod parser;
mod compiler;
mod codegen;
mod runtime;
mod noise;
pub mod features;

use std::ffi::{CStr, CString};
use std::os::raw::c_char;

/// Funcion hello para verificar que Java puede llamar a Rust
#[no_mangle]
pub extern "C" fn hello() -> *mut c_char {
    let message = CString::new("Hello from Ferrumius!").unwrap();
    message.into_raw()
}

/// Liberar string retornado por hello()
#[no_mangle]
pub extern "C" fn free_string(s: *mut c_char) {
    if !s.is_null() {
        unsafe {
            let _ = CString::from_raw(s);
        }
    }
}

/// Inicializar Ferrumius
#[no_mangle]
pub extern "C" fn init() -> i32 {
    // Fase 0: solo retornar 0 (OK)
    0
}

/// Verificar que la libreria cargo correctamente
#[no_mangle]
pub extern "C" fn version() -> *mut c_char {
    let version = CString::new("0.1.0").unwrap();
    version.into_raw()
}

/// Parsear RuleSource JSON a AST
/// Retorna 0 si hay error, 1 si es exitoso
#[no_mangle]
pub extern "C" fn parse_rule_source(json: *const c_char) -> i32 {
    if json.is_null() {
        return 0;
    }

    let json_str = unsafe {
        match CStr::from_ptr(json).to_str() {
            Ok(s) => s,
            Err(_) => return 0,
        }
    };

    let mut parser = parser::RuleParser::new();
    match parser.parse(json_str) {
        Ok(_) => 1,
        Err(_) => 0,
    }
}

/// Compilar reglas de superficie
/// Retorna handle a las reglas compiladas (usize como u64)
/// Fase 8: el handle apunta a un `Program` (bytecode plano), no al arbol IR.
///
/// Fase 9b: `biome_map_json` opcional (NULL = ids internos, como siempre).
/// Con mapa ({"minecraft:plains": 1, ...} = registry ids de MC) las condiciones
/// `biome_is` se compilan ESOS ids y un nombre ausente invalida la compilacion
/// (retorno 0 -> el llamador cae a vanilla). Asi el upcall column_context puede
/// devolver el registry id directo sin tabla de traduccion.
#[no_mangle]
pub extern "C" fn compile_rules(json: *const c_char, biome_map_json: *const c_char) -> u64 {
    if json.is_null() {
        return 0;
    }

    let json_str = unsafe {
        match CStr::from_ptr(json).to_str() {
            Ok(s) => s,
            Err(_) => return 0,
        }
    };

    let mut parser = parser::RuleParser::new();
    let ast = match parser.parse(json_str) {
        Ok(ast) => ast,
        Err(_) => return 0,
    };

    let mut compiler = if biome_map_json.is_null() {
        compiler::Compiler::new()
    } else {
        let map_str = unsafe {
            match CStr::from_ptr(biome_map_json).to_str() {
                Ok(s) => s,
                Err(_) => return 0,
            }
        };
        let map: std::collections::HashMap<String, u16> = match serde_json::from_str(map_str) {
            Ok(m) => m,
            Err(_) => return 0,
        };
        compiler::Compiler::with_biome_map(map)
    };

    let ir = compiler.compile(&ast);
    // Fase 8: flatten a bytecode plano (runtime de produccion).
    let mut prog = compiler::compile_program(&ir);
    // Fase 9b-G: tablas densas al Program (gradientes, bloques con Properties,
    // nombres de ruido) para exportarlas por FFI.
    let (gradients, blocks, noise_names) = compiler.take_tables();
    prog.gradients = gradients;
    prog.blocks = blocks;
    prog.noise_names = noise_names;
    if compiler.failed {
        return 0;
    }
    // out[] del batch es u8: mas de 255 bloques distintos truncaria los ids
    // (corrupcion silenciosa) -> regla no soportada, el caller cae a vanilla.
    if prog.blocks.len() > 255 {
        return 0;
    }

    // Guardar Program en un Box y retornar el puntero como handle
    let boxed = Box::new(prog);
    Box::into_raw(boxed) as u64
}

/// Fase 9b-G: numero de bloques de salida (indice = block_id del out[] batch).
#[no_mangle]
pub extern "C" fn block_count(handle: u64) -> u32 {
    if handle == 0 {
        return 0;
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    prog.blocks.len() as u32
}

/// Fase 9b-G: nombre del bloque i ("minecraft:stone"); NULL si OOB.
#[no_mangle]
pub extern "C" fn block_name_at(handle: u64, index: u32) -> *const c_char {
    if handle == 0 {
        return std::ptr::null();
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    match prog.blocks.get(index as usize) {
        Some(b) => b.name.as_ptr(),
        None => std::ptr::null(),
    }
}

/// Fase 9b-G: Properties del bloque i en formato `k=v,k=v` (vacio si none);
/// NULL si OOB. Java las reconstruye con StateDefinition.trySetValue.
#[no_mangle]
pub extern "C" fn block_props_at(handle: u64, index: u32) -> *const c_char {
    if handle == 0 {
        return std::ptr::null();
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    match prog.blocks.get(index as usize) {
        Some(b) => b.props.as_ptr(),
        None => std::ptr::null(),
    }
}

/// Fase 9b-G: numero de noises de la regla (indice = fila de noiseBuf).
#[no_mangle]
pub extern "C" fn noise_count(handle: u64) -> u32 {
    if handle == 0 {
        return 0;
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    prog.noise_names.len() as u32
}

/// Fase 9b-G: nombre del noise i ("minecraft:temperature"); NULL si OOB.
/// Java llena noiseBuf[i*256 + x + z*16] con NormalNoise.getValue(x, 0, z).
#[no_mangle]
pub extern "C" fn noise_name_at(handle: u64, index: u32) -> *const c_char {
    if handle == 0 {
        return std::ptr::null();
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    match prog.noise_names.get(index as usize) {
        Some(n) => n.as_ptr(),
        None => std::ptr::null(),
    }
}

/// Fase 9b: numero de gradientes del programa (indice = gradient_id).
#[no_mangle]
pub extern "C" fn gradient_count(handle: u64) -> u32 {
    if handle == 0 {
        return 0;
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    prog.gradients.len() as u32
}

/// Fase 9b: nombre del gradiente i (pointer NUL-terminated, valido hasta
/// free_compiled_rules; NULL si handle invalido o i fuera de rango).
#[no_mangle]
pub extern "C" fn gradient_name_at(handle: u64, index: u32) -> *const c_char {
    if handle == 0 {
        return std::ptr::null();
    }
    let prog = unsafe { &*(handle as *const compiler::Program) };
    match prog.gradients.get(index as usize) {
        Some(g) => g.name.as_ptr(),
        None => std::ptr::null(),
    }
}

/// Evaluar chunk con reglas compiladas
/// Retorna 0 si hay error, 1 si es exitoso
#[no_mangle]
pub extern "C" fn evaluate_chunk(
    handle: u64,
    chunk_data: *const u8,
    noise_data: *const f64,
    biome_data: *const u16,
    result_data: *mut u8,
) -> i32 {
    if handle == 0 || chunk_data.is_null() || noise_data.is_null() || biome_data.is_null() || result_data.is_null() {
        return 0;
    }

    // Recuperar Program del handle (bytecode plano, Fase 8)
    let prog = unsafe { &*(handle as *const compiler::Program) };

    // Crear contexto de evaluacion
    let mut ctx = runtime::SurfaceRuleContext::new();

    // Evaluar reglas con el evaluador lineal
    let evaluator = runtime::ProgramEvaluator::new();
    let result = evaluator.evaluate(prog, &mut ctx);

    // Escribir resultado
    if let Some(block_id) = result {
        unsafe {
            *result_data = block_id as u8;
        }
        1
    } else {
        0
    }
}

/// Evaluar TODAS las posiciones de un chunk en UNA sola llamada FFI (Fase 9).
///
/// Rust replica el escaneo EXACTO de vanilla `SurfaceSystem.buildSurface`
/// (líneas 106-156): por columna itera desde WORLD_SURFACE_WG+1 hacia abajo,
/// calculando stoneDepthAbove (i2), stoneDepthBelow (k3) y waterHeight (j2),
/// y evalúa la regla solo en posiciones `block == defaultBlock`.
///
/// Contrato:
/// - `columns`: 256 ColumnData (una por XZ, index x + z*16)
/// - `noise`: noise_count*256 f64 (index noise_id*256 + x + z*16); null si count=0
/// - `heights`: 256 i16 WORLD_SURFACE_WG RAW (index x + z*16)
/// - `chunk_data`: 98304 u8 block_id, index = x + z*16 + y_rel*256
///   (y_rel = y_abs + 64, rango y_abs [-64, 320))
/// - `block_flags`: 256 bytes por block_id (bitwise: AIR|FLUID|DEFAULT)
/// - `result_data`: 98304 u8 de salida, 0xFF = sin match
/// - `chunk_min_x/z`: origen del chunk (abs = min + local) para los upcalls
/// - `column_context_fn`: upcall LazyY (biome/temperature) - ver ADR 0009 Fase 9b-G
/// - `gradient_random_fn`: upcall PositionalRandomFactory.nextFloat por posicion
///
/// Retorna el numero de posiciones con match, o -1 si hay error de argumentos.
#[no_mangle]
pub extern "C" fn evaluate_chunk_batch(
    handle: u64,
    columns: *const runtime::ColumnData,
    noise: *const f64,
    noise_count: i32,
    heights: *const i16,
    chunk_data: *const u8,
    block_flags: *const u8,
    result_data: *mut u8,
    chunk_min_x: i32,
    chunk_min_z: i32,
    column_context_fn: Option<extern "C" fn(i32, i32, i32) -> u64>,
    gradient_random_fn: Option<extern "C" fn(i32, i32, i32, u32) -> f32>,
) -> i32 {
    if handle == 0 || columns.is_null() || heights.is_null()
        || chunk_data.is_null() || block_flags.is_null() || result_data.is_null() {
        return -1;
    }
    if noise_count < 0 || (noise_count > 0 && noise.is_null()) {
        return -1;
    }

    let prog = unsafe { &*(handle as *const compiler::Program) };
    let evaluator = runtime::ProgramEvaluator::new();

    let columns = unsafe { std::slice::from_raw_parts(columns, 256) };
    let heights = unsafe { std::slice::from_raw_parts(heights, 256) };
    let chunk_data = unsafe { std::slice::from_raw_parts(chunk_data, runtime::CHUNK_ELEMENTS) };
    let block_flags = unsafe { std::slice::from_raw_parts(block_flags, 256) };
    let noise_slice: &[f64] = if noise_count > 0 {
        unsafe { std::slice::from_raw_parts(noise, (noise_count as usize) * 256) }
    } else {
        &[]
    };

    let mut ctx = runtime::SurfaceRuleContext::with_inputs(noise_slice, heights);
    // Fase 9b: upcalls LazyY + origen del chunk (si ambos null = contrato Fase 9).
    ctx.set_upcalls(chunk_min_x, chunk_min_z, column_context_fn, gradient_random_fn, &prog.gradients);
    const FLAG_AIR: u8 = runtime::block_flags::AIR;
    const FLAG_FLUID: u8 = runtime::block_flags::FLUID;
    const FLAG_DEFAULT: u8 = runtime::block_flags::DEFAULT;
    let min_y = runtime::MIN_BUILD_HEIGHT;
    let y_off: i32 = -min_y; // 64: y_abs -> y_rel

    let mut matched: i32 = 0;
    // Sin resultados = 0xFF (para distinguir "sin match" de block_id 0).
    unsafe {
        std::ptr::write_bytes(result_data, 0xFF, runtime::CHUNK_ELEMENTS);
    }

    for z in 0..runtime::CHUNK_W {
        for x in 0..runtime::CHUNK_W {
            let col_idx = x + z * runtime::CHUNK_W;
            let col = &columns[col_idx];
            ctx.update_xz(col);
            ctx.x = x as i32;
            ctx.z = z as i32;

            // buildSurface: l1 = WORLD_SURFACE_WG + 1 (inicio del escaneo)
            let l1 = heights[col_idx] as i32 + 1;
            let mut stone_above: i32 = 0;                       // i2
            let mut water_h: i32 = i32::MIN;                    // j2
            let mut stone_below: i32 = i32::MAX;                // k2

            // Escaneo hacia abajo (vanilla: for i3 = l1; i3 >= minBuild; i3--)
            let start = l1.min((min_y + runtime::CHUNK_HEIGHT as i32) - 1);
            for y_abs in (min_y..=start).rev() {
                let y_rel = (y_abs + y_off) as usize;
                let flat = col_idx + y_rel * runtime::CHUNK_W * runtime::CHUNK_W;
                let flags = block_flags[chunk_data[flat] as usize];

                if flags & FLAG_AIR != 0 {
                    // aire: resetear contadores
                    stone_above = 0;
                    water_h = i32::MIN;
                } else if flags & FLAG_FLUID != 0 {
                    // fluido: registrar altura del primer fluido visto
                    if water_h == i32::MIN {
                        water_h = y_abs + 1;
                    }
                } else {
                    // solido: stoneBelow se calcula una vez por racha (k2 >= i3)
                    if stone_below >= y_abs {
                        stone_below = runtime::WAY_BELOW_MIN_Y_PUBLIC;
                        // buscar primer no-piedra hacia abajo (isStone = !air && !fluid)
                        let mut found = false;
                        for j3 in (min_y - 1..y_abs).rev() {
                            let j_rel = j3 + y_off;
                            if j_rel < 0 || j_rel as usize >= runtime::CHUNK_HEIGHT {
                                // fuera de rango -> vanilla getBlock devuelve air (no stone)
                                stone_below = j3 + 1;
                                found = true;
                                break;
                            }
                            let f = block_flags[chunk_data[col_idx + j_rel as usize * 256] as usize];
                            if f & FLAG_AIR != 0 || f & FLAG_FLUID != 0 {
                                stone_below = j3 + 1;
                                found = true;
                                break;
                            }
                        }
                        if !found {
                            stone_below = runtime::WAY_BELOW_MIN_Y_PUBLIC;
                        }
                    }
                    stone_above += 1;
                    let k3 = y_abs - stone_below + 1;           // stoneDepthBelow
                    ctx.update_y(stone_above, k3, water_h, y_abs);

                    // Solo donde el bloque es el default block se evalua la regla
                    if flags & FLAG_DEFAULT != 0 {
                        if let Some(block_id) = evaluator.evaluate(prog, &mut ctx) {
                            unsafe {
                                *result_data.add(flat) = block_id as u8;
                            }
                            matched += 1;
                        }
                    }
                }
            }
        }
    }
    matched
}

/// Liberar reglas compiladas
#[no_mangle]
pub extern "C" fn free_compiled_rules(handle: u64) {
    if handle == 0 {
        return;
    }

    unsafe {
        let _ = Box::from_raw(handle as *mut compiler::Program);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::runtime::SurfaceRuleContext;

    #[test]
    fn test_hello() {
        let ptr = hello();
        assert!(!ptr.is_null());
        unsafe {
            let s = CStr::from_ptr(ptr).to_str().unwrap();
            assert_eq!(s, "Hello from Ferrumius!");
            free_string(ptr);
        }
    }

    #[test]
    fn test_version() {
        let ptr = version();
        assert!(!ptr.is_null());
        unsafe {
            let s = CStr::from_ptr(ptr).to_str().unwrap();
            assert_eq!(s, "0.1.0");
            free_string(ptr);
        }
    }

    #[test]
    fn test_parse_rule_source() {
        let json = CString::new(r#"{
            "type": "minecraft:block",
            "result_state": {
                "Name": "minecraft:stone"
            }
        }"#).unwrap();

        let result = parse_rule_source(json.as_ptr());
        assert_eq!(result, 1);
    }

    #[test]
    fn test_evaluate_chunk_batch() {
        // Fase 9: batch replica el escaneo vanilla de buildSurface.
        // Setup: chunk todo default-block (stone), heightmap 319 (raw) para que
        // el escaneo cubra y_abs [319..-64] -> las 384 alturas de las 256 columnas.
        let json = CString::new(r#"{
            "type": "minecraft:block",
            "result_state": {"Name": "minecraft:stone"}
        }"#).unwrap();
        let handle = compile_rules(json.as_ptr(), std::ptr::null());
        assert!(handle != 0);

        let mut columns = vec![runtime::ColumnData::default(); 256];
        for c in columns.iter_mut() {
            c.height_wg = 319;
        }
        let noise = vec![0.5f64; 256];
        let heights = vec![319i16; 256];
        let chunk = vec![0u8; runtime::CHUNK_ELEMENTS]; // todo block_id 0
        let mut flags = vec![0u8; 256];
        flags[0] = runtime::block_flags::DEFAULT; // stone = default block
        let mut result = vec![0u8; runtime::CHUNK_ELEMENTS];

        let matched = evaluate_chunk_batch(
            handle,
            columns.as_ptr(),
            noise.as_ptr(),
            1,
            heights.as_ptr(),
            chunk.as_ptr(),
            flags.as_ptr(),
            result.as_mut_ptr(),
            0, 0, None, None,
        );
        assert_eq!(matched, runtime::CHUNK_ELEMENTS as i32,
            "todas las posiciones del escaneo deben matchear (block directo)");
        assert!(result.iter().all(|&b| b == 0), "block_id 0 en todas");

        // Regla con condicion FALSE (temperature_cold=0 por defecto) y sin
        // fallback: 0xFF en todo.
        let json2 = CString::new(r#"{
            "type": "minecraft:condition",
            "if_true": {"type": "minecraft:temperature"},
            "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}
        }"#).unwrap();
        let handle2 = compile_rules(json2.as_ptr(), std::ptr::null());
        assert!(handle2 != 0);
        let mut result2 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let matched2 = evaluate_chunk_batch(
            handle2,
            columns.as_ptr(),
            noise.as_ptr(),
            1,
            heights.as_ptr(),
            chunk.as_ptr(),
            flags.as_ptr(),
            result2.as_mut_ptr(),
            0, 0, None, None,
        );
        assert_eq!(matched2, 0, "temperature_cold=0 -> sin match");
        assert!(result2.iter().all(|&b| b == 0xFF), "sin match = 0xFF");

        free_compiled_rules(handle);
        free_compiled_rules(handle2);
    }

    /// Fase 9: el escaneo vanilla solo evalua posiciones SOLIDAS desde el
    /// heightmap hacia abajo, y solo donde el bloque es defaultBlock.
    #[test]
    fn test_batch_scans_from_heightmap() {
        let json = CString::new(r#"{
            "type": "minecraft:block",
            "result_state": {"Name": "minecraft:stone"}
        }"#).unwrap();
        let handle = compile_rules(json.as_ptr(), std::ptr::null());

        // heightmap raw = 10 -> escanea y_abs [11..-64] = 76 alturas x 256 col
        let mut columns = vec![runtime::ColumnData::default(); 256];
        for c in columns.iter_mut() {
            c.height_wg = 10;
        }
        let noise = vec![0.5f64; 256];
        let heights = vec![10i16; 256];
        let chunk = vec![0u8; runtime::CHUNK_ELEMENTS];
        let mut flags = vec![0u8; 256];
        flags[0] = runtime::block_flags::DEFAULT;
        let mut result = vec![0u8; runtime::CHUNK_ELEMENTS];

        let matched = evaluate_chunk_batch(
            handle,
            columns.as_ptr(),
            noise.as_ptr(),
            1,
            heights.as_ptr(),
            chunk.as_ptr(),
            flags.as_ptr(),
            result.as_mut_ptr(),
            0, 0, None, None,
        );
        // y_abs desde 10+1=11 hasta -64 -> 76 posiciones por columna
        let expected = 76 * 256;
        assert_eq!(matched, expected as i32,
            "solo escanea desde WORLD_SURFACE_WG+1 hacia abajo");
        // Sobre el heightmap (y_rel > 11+64) -> 0xFF sin evaluar
        let y_above = 11 + 64; // y_rel = 76 (y_abs = 12 estaria... mapear: y_rel = y_abs+64)
        assert_eq!(result[0 + 0 * 16 + (12 + 64) * 256], 0xFF,
            "por encima del heightmap no se evalua");
        assert_eq!(result[0 + 0 * 16 + (11 + 64) * 256], 0,
            "en el inicio del escaneo si se evalua");

        // Solo DEFAULT se evalua: marcar bloque 0 como no-default -> 0 matches
        flags[0] = 0;
        let mut result3 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let matched3 = evaluate_chunk_batch(
            handle,
            columns.as_ptr(),
            noise.as_ptr(),
            1,
            heights.as_ptr(),
            chunk.as_ptr(),
            flags.as_ptr(),
            result3.as_mut_ptr(),
            0, 0, None, None,
        );
        assert_eq!(matched3, 0, "sin defaultBlock no se evalua la regla");

        free_compiled_rules(handle);
    }

    /// Fase 9: stoneDepthAbove/Below y waterHeight calculados por el escaneo
    /// y usados por StoneDepthCondition (formula vanilla).
    #[test]
    fn test_batch_stone_depth_from_scan() {
        // Regla: stone_depth con offset grande -> i <= 1+offset (con add=false)
        // i = stoneDepthAbove. En la parte alta de la columna i es chica.
        let json = CString::new(r#"{
            "type": "minecraft:condition",
            "if_true": {"type": "minecraft:stone_depth", "offset": 2,
                         "add_surface_depth": false, "secondary_depth_range": 0,
                         "surface_type": "minecraft:default"},
            "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}
        }"#).unwrap();
        let handle = compile_rules(json.as_ptr(), std::ptr::null());
        assert!(handle != 0);

        let mut columns = vec![runtime::ColumnData::default(); 256];
        for c in columns.iter_mut() {
            c.height_wg = 10;
        }
        let noise = vec![0.5f64; 256];
        let heights = vec![10i16; 256];
        let chunk = vec![0u8; runtime::CHUNK_ELEMENTS];
        let mut flags = vec![0u8; 256];
        flags[0] = runtime::block_flags::DEFAULT;
        let mut result = vec![0u8; runtime::CHUNK_ELEMENTS];

        let matched = evaluate_chunk_batch(
            handle,
            columns.as_ptr(),
            noise.as_ptr(),
            1,
            heights.as_ptr(),
            chunk.as_ptr(),
            flags.as_ptr(),
            result.as_mut_ptr(),
            0, 0, None, None,
        );

        // Formula vanilla: i <= 1 + offset (2) = 3. i = stoneDepthAbove = 1,2,3
        // matchean; i >= 4 no. El escaneo cuenta bloques solidos consecutivos
        // desde el heightmap: y=11 -> i=1, y=10 -> i=2, ... y=9 -> i=3 (match),
        // y=8 -> i=4 (no match)... hasta y=-64 (i=76).
        // Posiciones con i<=3: 3 por columna x 256 = 768.
        assert_eq!(matched, 3 * 256,
            "solo stoneDepthAbove <= 1+offset matchea (formula vanilla)");
        // Verificar que las 3 primeras posiciones del escaneo matchearon
        let y11 = (11 + 64) * 256; // primer solido (i=1)
        let y8 = (8 + 64) * 256;   // i=4 -> no match
        assert_eq!(result[y11], 0, "i=1 <= 3 matchea");
        assert_eq!(result[y8], 0xFF, "i=4 > 3 no matchea");

        free_compiled_rules(handle);
    }

    #[test]
    fn test_evaluate_chunk_batch_rejects_null() {
        assert_eq!(evaluate_chunk_batch(
            0,
            std::ptr::null(),
            std::ptr::null(),
            0,
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null(),
            std::ptr::null_mut(),
            0, 0, None, None,
        ), -1);
    }

    /// Gate Fase 8: el bytecode plano (runtime de produccion) debe producir
    /// EXACTAMENTE los mismos resultados que el arbol IR en todas las posiciones
    /// de un chunk, para reglas con branch anidado, else y sequence.
    #[test]
    fn test_parity_tree_vs_flat_program() {
        use crate::runtime::{RuleEvaluator, ProgramEvaluator, SurfaceRuleContext};

        let cases = [
            // block simple
            r#"{"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}"#,
            // sequence con condicion true (above_preliminary -> True -> folding)
            r#"{"type":"minecraft:condition",
                "if_true":{"type":"minecraft:above_preliminary_surface"},
                "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:dirt"}}}"#,
            // condicion false -> Nop -> sequence vacia -> None
            r#"{"type":"minecraft:condition",
                "if_true":{"type":"minecraft:steep"},
                "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}}"#,
            // NOT de condicion false = true
            r#"{"type":"minecraft:condition",
                "if_true":{"type":"minecraft:not","invert":{"type":"minecraft:steep"}},
                "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:bedrock"}}}"#,
            // sequence de varias ramas con fallback final
            r#"{"type":"minecraft:sequence","sequence":[
                {"type":"minecraft:condition","if_true":{"type":"minecraft:steep"},
                 "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:cobblestone"}}},
                {"type":"minecraft:condition","if_true":{"type":"minecraft:hole"},
                 "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:gravel"}}},
                {"type":"minecraft:block","result_state":{"Name":"minecraft:sand"}}]}"#,
            // noise_threshold dentro de rango (0.5 en [0,1]) -> rama true
            r#"{"type":"minecraft:sequence","sequence":[
                {"type":"minecraft:condition",
                 "if_true":{"type":"minecraft:noise_threshold","noise":"minecraft:surface",
                            "min_threshold":0.0,"max_threshold":1.0},
                 "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}},
                {"type":"minecraft:block","result_state":{"Name":"minecraft:dirt"}}]}"#,
            // nested: condicion de condicion (branch con else interno via sequence)
            r#"{"type":"minecraft:sequence","sequence":[
                {"type":"minecraft:condition",
                 "if_true":{"type":"minecraft:not","invert":{
                    "type":"minecraft:noise_threshold","noise":"minecraft:surface",
                    "min_threshold":0.6,"max_threshold":0.7}},
                 "then_run":{"type":"minecraft:condition",
                    "if_true":{"type":"minecraft:hole"},
                    "then_run":{"type":"minecraft:block","result_state":{"Name":"minecraft:stone"}}}},
                {"type":"minecraft:block","result_state":{"Name":"minecraft:deepslate"}}]}"#,
        ];

        let tree_eval = RuleEvaluator::new();
        let flat_eval = ProgramEvaluator::new();

        for (case_i, json) in cases.iter().enumerate() {
            let mut parser = parser::RuleParser::new();
            let ast = parser.parse(json).expect("parse");
            let mut compiler = compiler::Compiler::new();
            let ir = compiler.compile(&ast);
            let prog = compiler::compile_program(&ir);

            let mut ctx_tree = SurfaceRuleContext::new();
            let mut ctx_flat = SurfaceRuleContext::new();

            // Todas las posiciones de un chunk completo.
            for y in 0..384i32 {
                for z in 0..16i32 {
                    for x in 0..16i32 {
                        ctx_tree.x = x; ctx_tree.y = y; ctx_tree.z = z;
                        ctx_flat.x = x; ctx_flat.y = y; ctx_flat.z = z;
                        let a = tree_eval.evaluate(&ir, &mut ctx_tree);
                        let b = flat_eval.evaluate(&prog, &mut ctx_flat);
                        assert_eq!(a, b,
                            "paridad rota en case {} en pos ({},{},{})", case_i, x, y, z);
                    }
                }
            }
        }
    }

    /// Diagnostico Fase 8: desglose del costo del batch en componentes puros
    /// (SIN FFM) para saber cuota del costo es loop de escritura vs interpreter.
    /// Correr con: cargo test --release profile_batch_cost -- --ignored --nocapture
    #[test]
    #[ignore]
    fn profile_batch_cost() {
        use crate::runtime::{RuleEvaluator, SurfaceRuleContext, CHUNK_ELEMENTS, CHUNK_H, CHUNK_W};
        use std::time::Instant;

        let rule_json = r#"{
          "type": "minecraft:sequence",
          "sequence": [
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:stone_depth", "offset": 0, "add_surface_depth": true,
                          "secondary_depth_range": 0, "surface_type": "minecraft:default"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:y_above", "anchor": "minecraft:sea_level",
                          "surface_depth_multiplier": 1, "add_stone_depth": false},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:dirt"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:hole"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:granite"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:noise_threshold", "noise": "minecraft:surface",
                          "min_threshold": 0.6, "max_threshold": 0.7},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:diorite"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:water", "offset": 0, "surface_depth_multiplier": 1,
                          "add_stone_depth": false},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:andesite"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:steep"},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:cobblestone"}}},
            {"type": "minecraft:condition",
             "if_true": {"type": "minecraft:not", "invert": {"type": "minecraft:steep"}},
             "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:bedrock"}}},
            {"type": "minecraft:block", "result_state": {"Name": "minecraft:deepslate"}}
          ]
        }"#;

        let mut parser = parser::RuleParser::new();
        let ast = parser.parse(rule_json).expect("parse");
        let mut compiler = compiler::Compiler::new();
        let ir = compiler.compile(&ast);
        // Runtime de produccion: bytecode plano real (Fase 8).
        let prog = compiler::compile_program(&ir);

        let evaluator = RuleEvaluator::new();
        let prog_eval = crate::runtime::ProgramEvaluator::new();
        let mut result = vec![0u8; CHUNK_ELEMENTS];
        let chunks = 20usize;
        let iters = 5usize;

        // Warmup
        for _ in 0..3 {
            loop_base(&mut result, chunks);
            loop_eval(&ir, &evaluator, &mut result, chunks);
            loop_program(&prog, &prog_eval, &mut result, chunks);
        }

        let t0 = Instant::now();
        for _ in 0..iters {
            loop_base(&mut result, chunks);
        }
        let base_ns = t0.elapsed().as_nanos() as f64 / (iters * chunks * CHUNK_ELEMENTS) as f64;

        let t1 = Instant::now();
        for _ in 0..iters {
            loop_eval(&ir, &evaluator, &mut result, chunks);
        }
        let eval_ns = t1.elapsed().as_nanos() as f64 / (iters * chunks * CHUNK_ELEMENTS) as f64;

        let t2 = Instant::now();
        for _ in 0..iters {
            loop_program(&prog, &prog_eval, &mut result, chunks);
        }
        let flat_ns = t2.elapsed().as_nanos() as f64 / (iters * chunks * CHUNK_ELEMENTS) as f64;

        println!("[desglose Rust puro, sin FFM]");
        println!("  1. loop_base (recorrer 98304 + escribir) : {:.2} ns/pos", base_ns);
        println!("  2. loop + evaluate (arbol IR Box/Vec)     : {:.2} ns/pos", eval_ns);
        println!("  3. loop + ProgramEvaluator (BYTECODE PLANO): {:.2} ns/pos", flat_ns);
        println!("  4. delta diseno de datos (arbol vs plano)  : {:+.2} ns/pos", flat_ns - eval_ns);
        println!("  (referencia: A/B Java I1 = 10.1 ns/pos; Rust+FFM batch = 13.0 ns/pos)");
    }

    fn loop_program(
        prog: &crate::compiler::Program,
        evaluator: &crate::runtime::ProgramEvaluator,
        result: &mut [u8],
        chunks: usize,
    ) {
        use crate::runtime::{CHUNK_ELEMENTS, CHUNK_HEIGHT, CHUNK_WIDTH};
        let mut ctx = crate::runtime::SurfaceRuleContext::new();
        for _ in 0..chunks {
            unsafe { std::ptr::write_bytes(result.as_mut_ptr(), 0xFF, CHUNK_ELEMENTS) };
            for y in 0..CHUNK_HEIGHT {
                for z in 0..CHUNK_WIDTH {
                    for x in 0..CHUNK_WIDTH {
                        ctx.x = x as i32;
                        ctx.y = y as i32;
                        ctx.z = z as i32;
                        if let Some(bid) = evaluator.evaluate(prog, &mut ctx) {
                            let idx = x + z * CHUNK_WIDTH + y * CHUNK_WIDTH * CHUNK_WIDTH;
                            unsafe { *result.as_mut_ptr().add(idx) = bid as u8; }
                        }
                    }
                }
            }
        }
        std::hint::black_box(&*result);
    }

    fn loop_base(result: &mut [u8], chunks: usize) {
        use crate::runtime::{CHUNK_ELEMENTS, CHUNK_HEIGHT, CHUNK_WIDTH};
        for _ in 0..chunks {
            unsafe { std::ptr::write_bytes(result.as_mut_ptr(), 0xFF, CHUNK_ELEMENTS) };
            for y in 0..CHUNK_HEIGHT {
                for z in 0..CHUNK_WIDTH {
                    for x in 0..CHUNK_WIDTH {
                        let idx = x + z * CHUNK_WIDTH + y * CHUNK_WIDTH * CHUNK_WIDTH;
                        unsafe { *result.as_mut_ptr().add(idx) = 7; }
                    }
                }
            }
        }
        std::hint::black_box(&*result);
    }

    fn loop_eval(
        ir: &crate::compiler::IRNode,
        evaluator: &crate::runtime::RuleEvaluator,
        result: &mut [u8],
        chunks: usize,
    ) {
        use crate::runtime::{CHUNK_ELEMENTS, CHUNK_HEIGHT, CHUNK_WIDTH};
        let mut ctx = crate::runtime::SurfaceRuleContext::new();
        for _ in 0..chunks {
            unsafe { std::ptr::write_bytes(result.as_mut_ptr(), 0xFF, CHUNK_ELEMENTS) };
            for y in 0..CHUNK_HEIGHT {
                for z in 0..CHUNK_WIDTH {
                    for x in 0..CHUNK_WIDTH {
                        ctx.x = x as i32;
                        ctx.y = y as i32;
                        ctx.z = z as i32;
                        if let Some(bid) = evaluator.evaluate(ir, &mut ctx) {
                            let idx = x + z * CHUNK_WIDTH + y * CHUNK_WIDTH * CHUNK_WIDTH;
                            unsafe { *result.as_mut_ptr().add(idx) = bid as u8; }
                        }
                    }
                }
            }
        }
        std::hint::black_box(&*result);
    }

    #[test]
    fn test_parse_invalid_json() {
        let json = CString::new("invalid json").unwrap();
        let result = parse_rule_source(json.as_ptr());
        assert_eq!(result, 0);
    }

    // -----------------------------------------------------------------------
    // Fase 9b-G: upcalls LazyY end-to-end (contrato v2) - ADR 0009
    // -----------------------------------------------------------------------

    /// Fase 9b-G: batch con upcall column_context - biome POR POSICION con
    /// coordenadas ABSOLUTAS (chunk origin) + mapa de biomas de MC en compile.
    #[test]
    fn test_batch_column_context_upcall() {
        use std::sync::atomic::{AtomicI32, AtomicU32, Ordering};
        static CALLS: AtomicU32 = AtomicU32::new(0);
        static FIRST_X: AtomicI32 = AtomicI32::new(-1);
        static FIRST_Y: AtomicI32 = AtomicI32::new(-1);
        static FIRST_Z: AtomicI32 = AtomicI32::new(-1);
        extern "C" fn colctx(x: i32, y: i32, z: i32) -> u64 {
            if CALLS.fetch_add(1, Ordering::SeqCst) == 0 {
                FIRST_X.store(x, Ordering::SeqCst);
                FIRST_Y.store(y, Ordering::SeqCst);
                FIRST_Z.store(z, Ordering::SeqCst);
            }
            7u64 | (1u64 << 16) // biome registry id=7, cold=1
        }
        extern "C" fn colctx_wrong(_x: i32, _y: i32, _z: i32) -> u64 {
            9u64 // id que no esta en biome_is
        }

        let json = CString::new(r#"{
            "type": "minecraft:condition",
            "if_true": {"type": "minecraft:biome", "biome_is": ["minecraft:plains"]},
            "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:stone"}}
        }"#).unwrap();
        let map = CString::new(r#"{"minecraft:plains": 7}"#).unwrap();

        // Mapa completo -> compila con el registry id de MC (7)
        let handle = compile_rules(json.as_ptr(), map.as_ptr());
        assert!(handle != 0, "mapa de biomas completo debe compilar");
        // Mapa incompleto (plains ausente) -> invalido, el caller cae a vanilla
        let bad_map = CString::new(r#"{"minecraft:desert": 3}"#).unwrap();
        assert_eq!(compile_rules(json.as_ptr(), bad_map.as_ptr()), 0,
            "bioma de la regla ausente del mapa -> handle 0");
        // Sin mapa -> ids internos (compat Fase 9)
        let legacy = compile_rules(json.as_ptr(), std::ptr::null());
        assert!(legacy != 0, "sin mapa sigue compilando (modo interno)");

        // Batch con upcall: chunk todo default, heightmap 319 -> escaneo completo
        let mut columns = vec![runtime::ColumnData::default(); 256];
        for c in columns.iter_mut() {
            c.height_wg = 319;
        }
        let noise = vec![0.5f64; 256];
        let heights = vec![319i16; 256];
        let chunk = vec![0u8; runtime::CHUNK_ELEMENTS];
        let mut flags = vec![0u8; 256];
        flags[0] = runtime::block_flags::DEFAULT;
        let mut result = vec![0u8; runtime::CHUNK_ELEMENTS];

        // origen (1000, 2000): el primer upcall debe ser abs (1000, 319, 2000)
        let matched = evaluate_chunk_batch(
            handle, columns.as_ptr(), noise.as_ptr(), 1, heights.as_ptr(),
            chunk.as_ptr(), flags.as_ptr(), result.as_mut_ptr(),
            1000, 2000, Some(colctx), None,
        );
        assert_eq!(matched, runtime::CHUNK_ELEMENTS as i32,
            "biome 7 via upcall matchea todas las posiciones default");
        assert_eq!(FIRST_X.load(Ordering::SeqCst), 1000, "upcall con X absoluto");
        assert_eq!(FIRST_Z.load(Ordering::SeqCst), 2000, "upcall con Z absoluto");
        assert_eq!(FIRST_Y.load(Ordering::SeqCst), 319, "primer y = heightmap+1... escaneo");
        assert!(CALLS.load(Ordering::SeqCst) > 0);

        // Biome id fuera de la lista -> 0 matches
        let mut result2 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let matched2 = evaluate_chunk_batch(
            handle, columns.as_ptr(), noise.as_ptr(), 1, heights.as_ptr(),
            chunk.as_ptr(), flags.as_ptr(), result2.as_mut_ptr(),
            1000, 2000, Some(colctx_wrong), None,
        );
        assert_eq!(matched2, 0, "biome 9 no esta en biome_is -> sin match");
        assert!(result2.iter().all(|&b| b == 0xFF), "sin match = 0xFF");

        free_compiled_rules(handle);
        free_compiled_rules(legacy);
    }

    /// Fase 9b-G: gradiente end-to-end - anchors resueltos + random posicional
    /// + getters FFI (gradient_count/gradient_name_at) para las factories Java.
    #[test]
    fn test_batch_gradient_upcall_and_name_getters() {
        use std::sync::atomic::{AtomicU32, Ordering};
        static CALLS: AtomicU32 = AtomicU32::new(0);
        extern "C" fn grad_always(_x: i32, _y: i32, _z: i32, _id: u32) -> f32 {
            CALLS.fetch_add(1, Ordering::SeqCst);
            1.0 // nunca < d0 (d0 <= 1.0) -> rama media siempre false
        }
        extern "C" fn grad_never(_x: i32, _y: i32, _z: i32, _id: u32) -> f32 {
            0.0 // siempre < d0 (d0 > 0 en la rama media) -> rama media siempre true
        }

        let json = CString::new(r#"{
            "type": "minecraft:condition",
            "if_true": {"type": "minecraft:vertical_gradient",
                "random_name": "minecraft:bedrock_floor",
                "true_at_and_below": {"above_bottom": 0},
                "false_at_and_above": {"above_bottom": 5}},
            "then_run": {"type": "minecraft:block", "result_state": {"Name": "minecraft:bedrock"}}
        }"#).unwrap();
        let handle = compile_rules(json.as_ptr(), std::ptr::null());
        assert!(handle != 0);

        // Getters FFI: Java resuelve PositionalRandomFactory por nombre
        assert_eq!(gradient_count(handle), 1, "un gradiente");
        unsafe {
            let p = gradient_name_at(handle, 0);
            assert!(!p.is_null());
            assert_eq!(CStr::from_ptr(p).to_str().unwrap(), "minecraft:bedrock_floor");
            assert!(gradient_name_at(handle, 1).is_null(), "OOB -> NULL");
        }
        assert_eq!(gradient_count(0), 0);

        let mut columns = vec![runtime::ColumnData::default(); 256];
        for c in columns.iter_mut() {
            c.height_wg = 319;
        }
        let noise = vec![0.5f64; 256];
        let heights = vec![319i16; 256];
        let chunk = vec![0u8; runtime::CHUNK_ELEMENTS];
        let mut flags = vec![0u8; 256];
        flags[0] = runtime::block_flags::DEFAULT;

        // Anclas: above_bottom 0 -> i = -64; above_bottom 5 -> j = -59.
        // Con random=1.0: solo y <= -64 matchea (256 posiciones = una por columna).
        let mut r1 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let m1 = evaluate_chunk_batch(
            handle, columns.as_ptr(), noise.as_ptr(), 1, heights.as_ptr(),
            chunk.as_ptr(), flags.as_ptr(), r1.as_mut_ptr(),
            0, 0, None, Some(grad_always),
        );
        assert_eq!(m1, 256, "solo y=-64 (y<=i) con random=1.0");
        assert!(CALLS.load(Ordering::SeqCst) > 0, "el upcall se consulto en la rama media");

        // Con random=0.0: y=-64 (<=i) + media -63..-60 -> 5*256 = 1280
        let mut r2 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let m2 = evaluate_chunk_batch(
            handle, columns.as_ptr(), noise.as_ptr(), 1, heights.as_ptr(),
            chunk.as_ptr(), flags.as_ptr(), r2.as_mut_ptr(),
            0, 0, None, Some(grad_never),
        );
        assert_eq!(m2, 5 * 256, "anclas resueltas: -64..-60 true, >=-59 false");

        // Sin upcall -> placeholder historico (true): todo el escaneo matchea
        let mut r3 = vec![0u8; runtime::CHUNK_ELEMENTS];
        let m3 = evaluate_chunk_batch(
            handle, columns.as_ptr(), noise.as_ptr(), 1, heights.as_ptr(),
            chunk.as_ptr(), flags.as_ptr(), r3.as_mut_ptr(),
            0, 0, None, None,
        );
        assert_eq!(m3, runtime::CHUNK_ELEMENTS as i32, "fallback sin upcall = true");

        free_compiled_rules(handle);
    }
}

// Ferrumius - Runtime de evaluacion de reglas compiladas
// Fase 4: Evaluacion de reglas en Rust
// Fase 9: datos de columna reales + formulas vanilla exactas (SurfaceRules.java)
// Optimizado: Vec con indexacion directa en vez de HashMap

use crate::compiler::{GradientDef, IRNode};

/// Tamano de chunk
pub const CHUNK_WIDTH: usize = 16;
pub const CHUNK_HEIGHT: usize = 384;
pub const CHUNK_SIZE: usize = CHUNK_WIDTH * CHUNK_WIDTH * CHUNK_HEIGHT;

// Aliases para FFI batch (lib.rs): chunk 16x384x16 (X,Y,Z).
pub const CHUNK_W: usize = CHUNK_WIDTH;
pub const CHUNK_H: usize = CHUNK_HEIGHT;
/// Elementos totales (block ids) de un chunk: 16*16*384.
pub const CHUNK_ELEMENTS: usize = CHUNK_WIDTH * CHUNK_WIDTH * CHUNK_HEIGHT;

/// DimensionType.WAY_BELOW_MIN_Y (vanilla buildSurface: sentinela de k2).
pub const WAY_BELOW_MIN_Y_PUBLIC: i32 = -30000000;
/// Min build height overworld (DimensionType.MIN_Y).
pub const MIN_BUILD_HEIGHT: i32 = -64;

/// Datos de una columna (X, Z) del chunk - contrato FFI Fase 9.
///
/// Corresponden a lo que vanilla calcula en `SurfaceRules.Context.updateXZ`
/// y `SurfaceSystem.getSurfaceDepth/getSurfaceSecondary`. Alineacion:
/// i32@0, i32@4, u16@8, i16@10, u8@12, pad@13-15, f64@16 -> 24 bytes.
#[repr(C)]
#[derive(Debug, Clone, Copy)]
pub struct ColumnData {
    /// SurfaceSystem.getSurfaceDepth(x, z)
    pub surface_depth: i32,
    /// Interpolacion vanilla de preliminarySurfaceLevel (Context.getMinSurfaceLevel)
    pub min_surface_level: i32,
    /// Id del bioma en la columna (MISMO mapeo que Program.biome interno; ver Fase 9b)
    pub biome_id: u16,
    /// Heightmap WORLD_SURFACE_WG + 1 (inicio del escaneo + steep)
    pub height_wg: i16,
    /// Biome.coldEnoughToSnow (2D en overworld; simplificacion documentada)
    pub temperature_cold: u8,
    pub _pad: [u8; 3],
    /// SurfaceSystem.getSurfaceSecondary(x, z)
    pub surface_secondary: f64,
}

impl Default for ColumnData {
    fn default() -> Self {
        ColumnData {
            surface_depth: 0,
            min_surface_level: 63,
            biome_id: 0,
            height_wg: 0,
            temperature_cold: 0,
            _pad: [0; 3],
            surface_secondary: 0.0,
        }
    }
}

/// Flags por block_id (bitmask) - contrato FFI Fase 9.
pub mod block_flags {
    /// Es aire (vanilla: blockstate.isAir())
    pub const AIR: u8 = 1;
    /// Tiene fluido (vanilla: !fluidState.isEmpty())
    pub const FLUID: u8 = 2;
    /// Es el default block del SurfaceSystem (vanilla: blockstate == defaultBlock;
    /// solo ahi se evalua la regla)
    pub const DEFAULT: u8 = 4;
}

/// Contexto de evaluacion de superficie (Fase 9: datos reales inyectados).
///
/// Por columna: se actualiza en `update_xz` (vanilla Context.updateXZ).
/// Por posicion: se actualiza en `update_y` (vanilla Context.updateY, llamado
/// desde el escaneo de buildSurface).
pub struct SurfaceRuleContext<'a> {
    // --- por columna (inyectados via ColumnData) ---
    pub surface_depth: i32,
    pub min_surface_level: i32,
    pub biome_id: u16,
    pub surface_secondary: f64,
    pub temperature_cold: bool,
    /// WORLD_SURFACE_WG + 1 (para steep)
    pub height_wg: i16,

    // --- por posicion (calculados por el escaneo vanilla) ---
    pub stone_depth_above: i32,
    pub stone_depth_below: i32,
    /// Integer.MIN_VALUE si no hay fluido (sentinela vanilla)
    pub water_height: i32,

    // --- posicion actual ---
    pub x: i32,
    pub y: i32,
    pub z: i32,

    // --- ruido precalculado por columna: index = noise_id*256 + x + z*16 ---
    noise_values: &'a [f64],

    /// Heightmap WORLD_SURFACE_WG del chunk (256 i16, index x + z*16, RAW sin +1).
    /// Steep compara vecinos con el valor raw; el escaneo de buildSurface anade +1.
    heights: &'a [i16],

    // --- Fase 9b: upcalls LazyY (vanilla resuelve biome/temperature/gradiente
    //     POR POSICION en Context.updateY con Suppliers.memoize; un eager array
    //     por posicion costaria decenas de ms/chunk - ver ADR 0009 Fase 9b-G) ---
    /// Defs de gradiente del Program (anchors i/j resueltos + nombre).
    gradients: &'a [GradientDef],
    /// fn(x,y,z) -> u64 empaquetado: biome registry id (bits 0-15) | cold u8 (16-23).
    column_context_fn: Option<extern "C" fn(i32, i32, i32) -> u64>,
    /// fn(x,y,z,gradient_id) -> nextFloat() de PositionalRandomFactory.at(x,y,z).
    gradient_random_fn: Option<extern "C" fn(i32, i32, i32, u32) -> f32>,
    /// Origen del chunk (minBlockX/minBlockZ) para convertir local -> absoluto.
    chunk_min_x: i32,
    chunk_min_z: i32,
    /// Memo del upcall column_context (espejo del memoize por y-step de vanilla).
    memo_pos: (i32, i32, i32),
    memo_packed: u64,
    memo_valid: bool,
}

impl<'a> SurfaceRuleContext<'a> {
    /// Contexto vacio (tests): sin ruido, sin heightmap, datos por defecto.
    pub fn new() -> Self {
        Self::with_inputs(&[], &[])
    }

    /// Contexto con tablas precalculadas (stride 256 por noise_id; heights 256).
    pub fn with_inputs(noise_values: &'a [f64], heights: &'a [i16]) -> Self {
        SurfaceRuleContext {
            surface_depth: 0,
            min_surface_level: 63,
            biome_id: 0,
            surface_secondary: 0.0,
            temperature_cold: false,
            height_wg: 0,
            stone_depth_above: 0,
            stone_depth_below: 0,
            water_height: i32::MIN,
            x: 0,
            y: 0,
            z: 0,
            noise_values,
            heights,
            gradients: &[],
            column_context_fn: None,
            gradient_random_fn: None,
            chunk_min_x: 0,
            chunk_min_z: 0,
            memo_pos: (i32::MIN, i32::MIN, i32::MIN),
            memo_packed: 0,
            memo_valid: false,
        }
    }

    /// Fase 9b: instala los upcalls LazyY + origen del chunk (evaluate_chunk_batch).
    /// Sin upcalls los checks caen a los campos por columna (compatibilidad tests).
    pub fn set_upcalls(
        &mut self,
        chunk_min_x: i32,
        chunk_min_z: i32,
        column_context_fn: Option<extern "C" fn(i32, i32, i32) -> u64>,
        gradient_random_fn: Option<extern "C" fn(i32, i32, i32, u32) -> f32>,
        gradients: &'a [GradientDef],
    ) {
        self.chunk_min_x = chunk_min_x;
        self.chunk_min_z = chunk_min_z;
        self.column_context_fn = column_context_fn;
        self.gradient_random_fn = gradient_random_fn;
        self.gradients = gradients;
        self.memo_valid = false;
    }

    /// Upcall memoizado de biome/temperature por posicion (Context.updateY vanilla).
    #[inline]
    fn column_context(&mut self, abs_x: i32, abs_y: i32, abs_z: i32) -> u64 {
        if self.memo_valid && self.memo_pos == (abs_x, abs_y, abs_z) {
            return self.memo_packed;
        }
        let f = match self.column_context_fn {
            Some(f) => f,
            None => return 0,
        };
        let packed = f(abs_x, abs_y, abs_z);
        self.memo_pos = (abs_x, abs_y, abs_z);
        self.memo_packed = packed;
        self.memo_valid = true;
        packed
    }

    /// Vanilla Context.updateXZ: inyecta datos de columna.
    pub fn update_xz(&mut self, col: &ColumnData) {
        self.surface_depth = col.surface_depth;
        self.min_surface_level = col.min_surface_level;
        self.biome_id = col.biome_id;
        self.surface_secondary = col.surface_secondary;
        self.temperature_cold = col.temperature_cold != 0;
        self.height_wg = col.height_wg;
    }

    /// Vanilla Context.updateY: inyecta resultados del escaneo de buildSurface.
    pub fn update_y(&mut self, stone_depth_above: i32, stone_depth_below: i32, water_height: i32, y: i32) {
        self.stone_depth_above = stone_depth_above;
        self.stone_depth_below = stone_depth_below;
        self.water_height = water_height;
        self.y = y;
    }

    /// Calcular index para caches 3D (x, y, z) - usado por los caches de gradiente.
    #[inline(always)]
    fn index_3d(x: i32, y: i32, z: i32) -> usize {
        ((x & 15) + (z & 15) * CHUNK_WIDTH as i32 + (y & 383) * CHUNK_WIDTH as i32 * CHUNK_WIDTH as i32) as usize
    }

    /// Ruido precalculado por columna (vanilla: normalnoise.getValue(x, 0, z)).
    /// Si no hay tabla, 0.5 (placeholder documentado, solo para tests).
    #[inline(always)]
    pub fn noise_value(&self, noise_id: u16) -> f64 {
        let idx = noise_id as usize * CHUNK_WIDTH * CHUNK_WIDTH
            + (self.x & 15) as usize
            + (self.z & 15) as usize * CHUNK_WIDTH;
        if idx < self.noise_values.len() {
            self.noise_values[idx]
        } else {
            0.5
        }
    }

    /// Mth.map vanilla (SurfaceRules StoneDepthCondition):
    /// map(v, inMin, inMax, outMin, outMax).
    #[inline(always)]
    fn map(v: f64, in_min: f64, in_max: f64, out_min: f64, out_max: f64) -> f64 {
        (v - in_min) * (out_max - out_min) / (in_max - in_min) + out_min
    }

    /// StoneDepthCondition.compute() vanilla exacto:
    /// `i <= 1 + offset + j + k` con i = ceiling ? below : above,
    /// j = add_surface_depth ? surfaceDepth : 0,
    /// k = secondary_range == 0 ? 0 : map(surfaceSecondary, -1, 1, 0, range).
    #[inline]
    pub fn check_stone_depth(&mut self, offset: i32, add_surface_depth: bool, secondary_depth_range: i32, ceiling: bool) -> bool {
        let i = if ceiling { self.stone_depth_below } else { self.stone_depth_above };
        let j = if add_surface_depth { self.surface_depth } else { 0 };
        let k = if secondary_depth_range == 0 {
            0
        } else {
            Self::map(self.surface_secondary, -1.0, 1.0, 0.0, secondary_depth_range as f64) as i32
        };
        i <= 1 + offset + j + k
    }

    /// HoleCondition.compute() vanilla: `surfaceDepth <= 0`.
    #[inline]
    pub fn check_hole(&self) -> bool {
        self.surface_depth <= 0
    }

    /// WaterCondition.compute() vanilla:
    /// `waterHeight == MIN_VALUE || y + (add ? stoneAbove : 0) >= waterHeight + offset + surfaceDepth * mult`
    #[inline]
    pub fn check_water(&self, offset: i32, surface_depth_multiplier: i32, add_stone_depth: bool) -> bool {
        if self.water_height == i32::MIN {
            return true;
        }
        let lhs = self.y + if add_stone_depth { self.stone_depth_above } else { 0 };
        lhs >= self.water_height + offset + self.surface_depth * surface_depth_multiplier
    }

    /// YCondition.compute() vanilla: `y + (add ? stoneAbove : 0) >= anchor_y + surfaceDepth * mult`.
    #[inline]
    pub fn check_y_above(&self, anchor_y: i32, surface_depth_multiplier: i32, add_stone_depth: bool) -> bool {
        let lhs = self.y + if add_stone_depth { self.stone_depth_above } else { 0 };
        lhs >= anchor_y + self.surface_depth * surface_depth_multiplier
    }

    /// AbovePreliminarySurfaceCondition vanilla: `blockY >= minSurfaceLevel`.
    #[inline]
    pub fn check_above_preliminary(&self) -> bool {
        self.y >= self.min_surface_level
    }

    /// TemperatureHelperCondition vanilla (ref-src:418-425):
    /// `biome.coldEnoughToSnow(pos.set(blockX, blockY, blockZ))` - POR POSICION.
    /// Con upcall: bit 16-23 del packed de column_context. Sin upcall: el flag
    /// por columna (compatibilidad con el contrato Fase 9 / tests sinteticos).
    #[inline]
    pub fn check_temperature(&mut self) -> bool {
        if self.column_context_fn.is_some() {
            let ax = self.chunk_min_x + self.x;
            let az = self.chunk_min_z + self.z;
            let packed = self.column_context(ax, self.y, az);
            return ((packed >> 16) & 0xFF) != 0;
        }
        self.temperature_cold
    }

    /// SteepMaterialCondition.compute() vanilla exacto: compara heightmap
    /// WORLD_SURFACE_WG de vecinos con clamp dentro del chunk (max/min 0..15):
    /// `h(i, min(j+1,15)) >= h(i, max(j-1,0)) + 4` o el eje X equivalente.
    pub fn check_steep(&self) -> bool {
        if self.heights.len() < 256 {
            return false; // sin heightmap: no steep (placeholder documentado)
        }
        let heights = self.heights;
        let i = (self.x & 15) as usize;
        let j = (self.z & 15) as usize;
        let h_at = |x: usize, z: usize| -> i32 {
            if x < 16 && z < 16 { heights[x + z * 16] as i32 } else { 0 }
        };
        let k = j.saturating_sub(1);
        let l = (j + 1).min(15);
        if h_at(i, l) >= h_at(i, k) + 4 {
            return true;
        }
        let k1 = i.saturating_sub(1);
        let l1 = (i + 1).min(15);
        h_at(k1, j) >= h_at(l1, j) + 4
    }

    /// VerticalGradientCondition vanilla EXACTO (ref-src:749-767):
    /// `y <= i -> true; y >= j -> false; else nextFloat() < Mth.map(y, i, j, 1, 0)`.
    /// i/j = anchors resueltos en el compilador; nextFloat = upcall
    /// PositionalRandomFactory.at(absX, y, absZ) de Java (RandomState).
    /// Sin upcall o sin rango: placeholder documentado `true` (Fase 9).
    #[inline]
    pub fn check_vertical_gradient(&mut self, gradient_id: u16) -> bool {
        let range = self.gradients.get(gradient_id as usize);
        let upcall = self.gradient_random_fn;
        match (range, upcall) {
            (Some(g), Some(f)) => {
                let y = self.y;
                if y <= g.true_below {
                    return true;
                }
                if y >= g.false_above {
                    return false;
                }
                let d0 = Self::map(y as f64, g.true_below as f64, g.false_above as f64, 1.0, 0.0);
                let ax = self.chunk_min_x + self.x;
                let az = self.chunk_min_z + self.z;
                let r = f(ax, y, az, gradient_id as u32);
                (r as f64) < d0
            }
            // Fallback: sin datos completos no se decide el random -> mismo
            // comportamiento historico (true) para no romper los tests Fase 8.
            _ => true,
        }
    }

    /// BiomeCondition vanilla (ref-src:179-187): `context.biome.get().is(set)`
    /// con biome memoizado POR POSICION en Context.updateY (Fase 9b: antes era
    /// un u16 por columna - incorrecto con biomas verticales).
    #[inline]
    pub fn check_biome(&mut self, biome_ids: &[u16]) -> bool {
        let id = if self.column_context_fn.is_some() {
            let ax = self.chunk_min_x + self.x;
            let az = self.chunk_min_z + self.z;
            (self.column_context(ax, self.y, az) & 0xFFFF) as u16
        } else {
            self.biome_id
        };
        biome_ids.contains(&id)
    }
}

impl<'a> Default for SurfaceRuleContext<'a> {
    fn default() -> Self {
        Self::new()
    }
}

/// Evaluador de reglas compiladas (arbol IR - referencia/oracle de tests)
pub struct RuleEvaluator;

/// Evaluador de condiciones UNICO (Fase 9): formulas vanilla exactas de
/// SurfaceRules.java, compartido por el arbol IR y el bytecode plano.
/// Garantiza que ambos motores evaluen identico (gate de paridad).
pub fn eval_condition(condition: &crate::compiler::IRCondition, ctx: &mut SurfaceRuleContext) -> bool {
    use crate::compiler::IRCondition;
    match condition {
        // NoiseThresholdCondition vanilla: getValue(x, 0, z) precalculado en [min,max]
        IRCondition::NoiseThreshold { noise_id, min_threshold, max_threshold } => {
            let value = ctx.noise_value(*noise_id);
            value >= *min_threshold && value <= *max_threshold
        }
        // BiomeCondition vanilla: bioma en la lista
        IRCondition::BiomeCheck { biome_ids } => ctx.check_biome(biome_ids),
        // StoneDepthCondition vanilla: i <= 1 + offset + j + k (ceiling via surface_type)
        IRCondition::StoneDepthCheck { offset, add_surface_depth, secondary_depth_range, ceiling } => {
            ctx.check_stone_depth(*offset, *add_surface_depth, *secondary_depth_range, *ceiling)
        }
        // VerticalGradientCondition: placeholder documentado (Fase 9b)
        IRCondition::VerticalGradientCheck { gradient_id } => {
            ctx.check_vertical_gradient(*gradient_id)
        }
        // YCondition vanilla: y + (add ? above : 0) >= anchor_y + depth * mult
        IRCondition::YAboveCheck { anchor_y, surface_depth_multiplier, add_stone_depth } => {
            ctx.check_y_above(*anchor_y, *surface_depth_multiplier, *add_stone_depth)
        }
        // WaterCondition vanilla: MIN_VALUE || y + ... >= waterHeight + offset + depth * mult
        IRCondition::WaterCheck { offset, surface_depth_multiplier, add_stone_depth } => {
            ctx.check_water(*offset, *surface_depth_multiplier, *add_stone_depth)
        }
        // TemperatureHelperCondition vanilla: biome.coldEnoughToSnow
        IRCondition::TemperatureCheck => ctx.check_temperature(),
        // SteepMaterialCondition vanilla: heightmap vecino >= +4
        IRCondition::SteepCheck => ctx.check_steep(),
        // HoleCondition vanilla: surfaceDepth <= 0
        IRCondition::HoleCheck => ctx.check_hole(),
        // AbovePreliminarySurfaceCondition vanilla: blockY >= minSurfaceLevel
        IRCondition::AbovePreliminary => ctx.check_above_preliminary(),
        IRCondition::Not { condition } => !eval_condition(condition, ctx),
        IRCondition::True => true,
        IRCondition::False => false,
    }
}

impl RuleEvaluator {
    pub fn new() -> Self {
        RuleEvaluator
    }

    /// Evaluar regla compilada
    pub fn evaluate(&self, ir: &IRNode, ctx: &mut SurfaceRuleContext) -> Option<u16> {
        match ir {
            IRNode::Block { block_id } => Some(*block_id),
            IRNode::Sequence { instructions } => {
                for instr in instructions {
                    if let Some(result) = self.evaluate(instr, ctx) {
                        return Some(result);
                    }
                }
                None
            }
            IRNode::Branch { condition, then_branch, else_branch } => {
                if eval_condition(condition, ctx) {
                    self.evaluate(then_branch, ctx)
                } else if let Some(else_branch) = else_branch {
                    self.evaluate(else_branch, ctx)
                } else {
                    None
                }
            }
            IRNode::UnrolledLoop { count, body } => {
                for _ in 0..*count {
                    if let Some(result) = self.evaluate(body, ctx) {
                        return Some(result);
                    }
                }
                None
            }
            IRNode::Nop => None,
        }
    }
}

/// Evaluador de BYTECODE PLANO (Fase 8) - runtime de produccion.
///
/// Loop lineal sobre &[Instr] con la MISMA semantica que el arbol IR
/// (ver compile_program). Diagnostico medido: 5.5 vs 14.2 ns/pos del arbol.
pub struct ProgramEvaluator;

impl ProgramEvaluator {
    pub fn new() -> Self {
        ProgramEvaluator
    }

    /// Evaluar un programa plano. `code` termina garantizadamente en `End`
    /// (compile_program lo emite), por lo que el loop no necesita bound check
    /// extra por instruccion mas alla del index.
    pub fn evaluate(
        &self,
        prog: &crate::compiler::Program,
        ctx: &mut SurfaceRuleContext,
    ) -> Option<u16> {
        let code = &prog.code;
        let conds = &prog.conds;
        let mut pc: usize = 0;
        loop {
            match code[pc] {
                crate::compiler::Instr::Test(idx, off) => {
                    let cond = &conds[idx as usize];
                    // Evaluador UNICO compartido con el arbol IR (garantia de paridad).
                    if eval_condition(cond, ctx) {
                        pc += 1;
                    } else {
                        pc = (pc as i32 + off) as usize;
                    }
                }
                crate::compiler::Instr::Jump(off) => {
                    pc = (pc as i32 + off) as usize;
                }
                crate::compiler::Instr::Emit(id) => return Some(id),
                crate::compiler::Instr::End => return None,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compiler::Compiler;
    use crate::parser::RuleParser;

    #[test]
    fn test_evaluate_block() {
        let json = r#"{
            "type": "minecraft:block",
            "result_state": {
                "Name": "minecraft:stone"
            }
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        let ir = compiler.compile(&ast);

        let evaluator = RuleEvaluator::new();
        let mut ctx = SurfaceRuleContext::new();
        let result = evaluator.evaluate(&ir, &mut ctx);

        assert_eq!(result, Some(0));
    }

    #[test]
    fn test_evaluate_sequence() {
        let json = r#"{
            "type": "minecraft:sequence",
            "sequence": [
                {
                    "type": "minecraft:block",
                    "result_state": {
                        "Name": "minecraft:stone"
                    }
                },
                {
                    "type": "minecraft:block",
                    "result_state": {
                        "Name": "minecraft:dirt"
                    }
                }
            ]
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        let ir = compiler.compile(&ast);

        let evaluator = RuleEvaluator::new();
        let mut ctx = SurfaceRuleContext::new();
        let result = evaluator.evaluate(&ir, &mut ctx);

        assert_eq!(result, Some(0));
    }

    #[test]
    fn test_evaluate_condition_true() {
        let json = r#"{
            "type": "minecraft:condition",
            "if_true": {
                "type": "minecraft:above_preliminary_surface"
            },
            "then_run": {
                "type": "minecraft:block",
                "result_state": {
                    "Name": "minecraft:grass_block"
                }
            }
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        let ir = compiler.compile(&ast);

        let evaluator = RuleEvaluator::new();
        let mut ctx = SurfaceRuleContext::new();
        // Fase 9: above_preliminary es `y >= minSurfaceLevel` (vanilla), no
        // constante true. y=63 >= 63 -> true.
        ctx.y = 63;
        let result = evaluator.evaluate(&ir, &mut ctx);

        assert_eq!(result, Some(0));
    }

    #[test]
    fn test_evaluate_condition_false() {
        let json = r#"{
            "type": "minecraft:condition",
            "if_true": {
                "type": "minecraft:not",
                "invert": {
                    "type": "minecraft:above_preliminary_surface"
                }
            },
            "then_run": {
                "type": "minecraft:block",
                "result_state": {
                    "Name": "minecraft:stone"
                }
            }
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        let ir = compiler.compile(&ast);

        let evaluator = RuleEvaluator::new();
        let mut ctx = SurfaceRuleContext::new();
        // Fase 9: y=63 >= min(63) -> above=true -> not -> false -> None
        ctx.y = 63;
        let result = evaluator.evaluate(&ir, &mut ctx);

        assert_eq!(result, None);
    }

    #[test]
    fn test_evaluate_noise_threshold() {
        let json = r#"{
            "type": "minecraft:condition",
            "if_true": {
                "type": "minecraft:noise_threshold",
                "noise": "minecraft:surface",
                "min_threshold": 0.0,
                "max_threshold": 1.0
            },
            "then_run": {
                "type": "minecraft:block",
                "result_state": {
                    "Name": "minecraft:stone"
                }
            }
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        let ir = compiler.compile(&ast);

        let evaluator = RuleEvaluator::new();
        let mut ctx = SurfaceRuleContext::new();
        let result = evaluator.evaluate(&ir, &mut ctx);

        // Fase 9b-G: los ids de bloque son DENSOS (espacio propio); el ruido ya
        // no consume ids compartidos -> stone es el primer bloque = id 0.
        // (Antes valia Some(1) porque noise y block compartian next_id - el
        // bug documentado en ADR 0009 G1 que rompia el stride noise_id*256.)
        assert_eq!(result, Some(0));
    }

    #[test]
    fn test_noise_value_inyectado() {
        // Fase 9: el ruido viene precalculado por columna (index noise_id*256 + x + z*16).
        // x,z en [0,16) -> mask & 15 en el acceso.
        let mut tabla = vec![0.0f64; 256];
        tabla[10 + 5 * 16] = 0.42;
        let ctx = SurfaceRuleContext::with_inputs(&tabla, &[]);

        let mut ctx = ctx;
        ctx.x = 10;
        ctx.z = 5;
        assert_eq!(ctx.noise_value(0), 0.42);
        // Fuera de la tabla -> placeholder documentado 0.5
        ctx.x = 15;
        ctx.z = 15;
        assert_eq!(ctx.noise_value(5), 0.5);
    }

    #[test]
    fn test_vertical_gradient_real_anchors_and_random() {
        // Fase 9b: VerticalGradientCondition vanilla EXACTO (ref-src:749-767).
        // Rango: above_bottom 0..5 -> i=-64, j=-59 (anchors resueltos por el
        // compilador; aca se construye igual que hace el Program).
        let mut ctx = SurfaceRuleContext::new();
        let grads = vec![GradientDef {
            name: std::ffi::CString::new("minecraft:bedrock_floor").unwrap(),
            true_below: -64,
            false_above: -59,
        }];
        extern "C" fn grad_rand(_x: i32, _y: i32, _z: i32, _id: u32) -> f32 {
            0.7 // constante: d0 > 0.7 solo cerca de i
        }
        ctx.set_upcalls(0, 0, None, Some(grad_rand), &grads);

        // y <= i -> true siempre (el random no se consulta)
        ctx.y = -70;
        assert!(ctx.check_vertical_gradient(0));
        ctx.y = -64;
        assert!(ctx.check_vertical_gradient(0));
        // y >= j -> false siempre
        ctx.y = -59;
        assert!(!ctx.check_vertical_gradient(0));
        ctx.y = -50;
        assert!(!ctx.check_vertical_gradient(0));
        // Rama media: d0 = 1 - (y+64)/5
        // y=-63 -> d0=0.8; 0.7 < 0.8 -> true
        ctx.y = -63;
        assert!(ctx.check_vertical_gradient(0));
        // y=-60 -> d0=0.2; 0.7 < 0.2 -> false
        ctx.y = -60;
        assert!(!ctx.check_vertical_gradient(0));
    }

    #[test]
    fn test_vertical_gradient_fallback_without_upcall() {
        // Sin gradient_random_fn -> placeholder historico true (Fase 8/9).
        let mut ctx = SurfaceRuleContext::new();
        let grads = vec![GradientDef {
            name: std::ffi::CString::new("g").unwrap(),
            true_below: -64,
            false_above: -59,
        }];
        ctx.set_upcalls(0, 0, None, None, &grads);
        ctx.y = -50;
        assert!(ctx.check_vertical_gradient(0));
    }

    #[test]
    fn test_column_context_upcall_biome_temperature_memo() {
        // Fase 9b: biome/temperature POR POSICION via upcall, memo por y-step
        // (espejo de Suppliers.memoize de Context.updateY - ref-src:318-320).
        static CALLS: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        static LAST_XYZ: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(0);
        extern "C" fn colctx(x: i32, y: i32, z: i32) -> u64 {
            CALLS.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            LAST_XYZ.store((x as i64) << 40 ^ (z as i64 & 0xFFFFF) ^ ((y as i64) << 20),
                std::sync::atomic::Ordering::SeqCst);
            7u64 | (1u64 << 16) // biome registry id=7, cold=1
        }

        let mut ctx = SurfaceRuleContext::new();
        ctx.set_upcalls(1000, 2000, Some(colctx), None, &[]);
        ctx.x = 3;
        ctx.z = 4;
        ctx.y = -10;

        assert!(ctx.check_biome(&[7]));
        let after_first = CALLS.load(std::sync::atomic::Ordering::SeqCst);
        assert_eq!(after_first, 1, "un upcall en la primera consulta");
        // Mismo y-step (biome + temperature) -> memo: sin llamada nueva
        assert!(ctx.check_temperature());
        assert_eq!(CALLS.load(std::sync::atomic::Ordering::SeqCst), 1, "memo comparte biome/temperature");
        // Bioma que no es -> sin llamada nueva tampoco (id ya resuelto)
        assert!(!ctx.check_biome(&[9]));
        assert_eq!(CALLS.load(std::sync::atomic::Ordering::SeqCst), 1);
        // Cambia y -> nuevo upcall
        ctx.y = -11;
        assert!(ctx.check_biome(&[7]));
        assert_eq!(CALLS.load(std::sync::atomic::Ordering::SeqCst), 2);

        // Sin upcall -> flag por columna (compat contrato Fase 9)
        let mut ctx2 = SurfaceRuleContext::new();
        ctx2.temperature_cold = true;
        ctx2.biome_id = 4;
        ctx2.set_upcalls(0, 0, None, None, &[]);
        assert!(ctx2.check_temperature());
        assert!(ctx2.check_biome(&[4]));
    }

    #[test]
    fn test_stone_depth_formula_vanilla() {
        // Vanilla: i <= 1 + offset + j + k
        let mut ctx = SurfaceRuleContext::new();
        ctx.stone_depth_above = 5;
        ctx.surface_depth = 2;
        ctx.surface_secondary = 0.0;

        // i=5, offset=0, j=2 (add=true), k=0 (range=0) -> 5 <= 1+0+2+0 = 3? NO
        assert!(!ctx.check_stone_depth(0, true, 0, false));
        // offset=4 -> 5 <= 1+4+2 = 7? SI
        assert!(ctx.check_stone_depth(4, true, 0, false));
        // ceiling usa stone_depth_below
        ctx.stone_depth_below = 0;
        assert!(ctx.check_stone_depth(0, true, 0, true));
        // k: secondary_range=4, secondary=0.0 -> map(0, -1, 1, 0, 4) = 2
        // i=5 <= 1+0+0+2 = 3? NO
        ctx.surface_depth = 0;
        assert!(!ctx.check_stone_depth(0, false, 4, false));
        // i=0 (below) con ceiling: 0 <= 3? SI
        assert!(ctx.check_stone_depth(0, false, 4, true));
    }

    #[test]
    fn test_water_formula_vanilla() {
        let mut ctx = SurfaceRuleContext::new();
        ctx.water_height = i32::MIN; // sin fluido -> siempre true
        assert!(ctx.check_water(0, 1, false));

        ctx.water_height = 63;
        ctx.y = 62;
        ctx.stone_depth_above = 0;
        ctx.surface_depth = 0;
        // 62 >= 63 + 0 + 0? NO
        assert!(!ctx.check_water(0, 1, false));
        ctx.y = 63;
        assert!(ctx.check_water(0, 1, false));
        // add_stone_depth suma above al lado izquierdo
        ctx.y = 62;
        ctx.stone_depth_above = 1;
        assert!(ctx.check_water(0, 1, true));
    }

    #[test]
    fn test_y_above_formula_vanilla() {
        let mut ctx = SurfaceRuleContext::new();
        ctx.y = 62;
        ctx.surface_depth = 0;
        ctx.stone_depth_above = 0;
        // anchor_y=63 (sea level absoluto): 62 >= 63? NO
        assert!(!ctx.check_y_above(63, 1, false));
        ctx.y = 63;
        assert!(ctx.check_y_above(63, 1, false));
        // surfaceDepth*mult al lado derecho
        ctx.y = 60;
        ctx.surface_depth = 4;
        // 60 >= 63 + 4*1 = 67? NO
        assert!(!ctx.check_y_above(63, 1, false));
        // mult=0 -> 60 >= 63? NO; mult=-1 -> 60 >= 59? SI
        assert!(ctx.check_y_above(63, -1, false));
    }

    #[test]
    fn test_above_preliminary_vanilla() {
        let mut ctx = SurfaceRuleContext::new();
        ctx.min_surface_level = 63;
        ctx.y = 62;
        assert!(!ctx.check_above_preliminary());
        ctx.y = 63;
        assert!(ctx.check_above_preliminary());
    }

    #[test]
    fn test_hole_temperature_vanilla() {
        let mut ctx = SurfaceRuleContext::new();
        ctx.surface_depth = 1;
        assert!(!ctx.check_hole());
        ctx.surface_depth = 0;
        assert!(ctx.check_hole());

        ctx.temperature_cold = false;
        assert!(!ctx.check_temperature());
        ctx.temperature_cold = true;
        assert!(ctx.check_temperature());
    }

    #[test]
    fn test_steep_formula_vanilla() {
        // Sin heightmap -> false (placeholder documentado)
        let ctx = SurfaceRuleContext::new();
        assert!(!ctx.check_steep());

        // Plano: sin saltos >= 4 -> false
        let heights_plano = vec![60i16; 256];
        let mut ctx = SurfaceRuleContext::with_inputs(&[], &heights_plano);
        ctx.x = 8;
        ctx.z = 8;
        assert!(!ctx.check_steep());

        // Salto +5 en el vecino Z (8,9): h(8,9)=65 >= h(8,7)=60 + 4 -> true
        let mut heights_salto = vec![60i16; 256];
        heights_salto[8 + 9 * 16] = 65;
        let mut ctx = SurfaceRuleContext::with_inputs(&[], &heights_salto);
        ctx.x = 8;
        ctx.z = 8;
        assert!(ctx.check_steep());

        // Clamp de bordes vanilla: en z=0 usa max(j-1, 0)=0 (no lee negativo)
        let mut heights_borde = vec![60i16; 256];
        heights_borde[8 + 1 * 16] = 65;
        let mut ctx = SurfaceRuleContext::with_inputs(&[], &heights_borde);
        ctx.x = 8;
        ctx.z = 0;
        // h(8, min(1,15)=1)=65 >= h(8, max(-1,0)=0)=60 + 4 -> true
        assert!(ctx.check_steep());
    }

    #[test]
    fn test_index_3d() {
        assert_eq!(SurfaceRuleContext::index_3d(0, 0, 0), 0);
        assert_eq!(SurfaceRuleContext::index_3d(15, 0, 0), 15);
        assert_eq!(SurfaceRuleContext::index_3d(0, 1, 0), 256);
        assert_eq!(SurfaceRuleContext::index_3d(0, 0, 1), 16);
    }
}

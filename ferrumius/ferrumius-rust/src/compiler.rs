// Ferrumius - Compilador AST -> Rust IR
// Fase 2: Compilador a Rust IR optimizado

use crate::parser::{ConditionNode, RuleNode};
use std::collections::HashMap;

/// Defaults overworld para resolver VerticalAnchor (DimensionType 1.21):
/// min_y = -64, altura = 384 -> gen_depth = 384.
pub const WORLD_MIN_Y: i32 = -64;
pub const WORLD_GEN_DEPTH: i32 = 384;

// ---------------------------------------------------------------------------
// Fase 8: BYTECODE PLANO (reemplazo el arbol IR como runtime de produccion)
//
// Diagnostico medido (profile_batch_cost): evaluar el arbol IR recursivo
// (Box/Vec por nodo) cuesta 14.2 ns/pos vs 5.5 ns/pos con bytecode lineal
// mismo trabajo = 2.6x por SOLO el diseno de datos (heap + pointer chasing
// por posicion). El baseline Java I1 ya usaba int[] plano; el "compilador
// a bytecode" de Ferrumius generaba un AST en heap. Este modulo cierra ese
// hueco: flatten con patch de saltos, evaluacion lineal.
// ---------------------------------------------------------------------------

/// Instruccion de bytecode plano (8 bytes, cache-friendly).
#[derive(Debug, Clone, Copy)]
pub enum Instr {
    /// Evalua conds[idx]; si true pc+=1, si false pc = pc + off (offset con signo
    /// desde la posicion de ESTA instruccion).
    Test(u32, i32),
    /// pc = pc + off (siempre hacia adelante en el diseno actual).
    Jump(i32),
    /// Retorna Some(block_id) - fin de evaluacion.
    Emit(u16),
    /// Retorna None - fin de evaluacion.
    End,
}

/// Programa compilado: codigo lineal + tabla de condiciones separada.
/// El handle FFI apunta a esto (Box<Program>).
///
/// Fase 9b: `gradients` expone por gradient_id el nombre (para que Java resuelva
/// el `PositionalRandomFactory` de RandomState) y los anchors ya resueltos a Y
/// absoluto (i = true_at_and_below, j = false_at_and_above) - vanilla
/// VerticalGradientCondition.compute.
#[derive(Debug, Clone)]
pub struct GradientDef {
    /// Nombre vanilla del gradiente ("minecraft:bedrock_floor", ...).
    /// CString: el puntero se expone por FFI sin copias.
    pub name: std::ffi::CString,
    /// i: y <= true_below -> true
    pub true_below: i32,
    /// j: y >= false_above -> false
    pub false_above: i32,
}

/// Fase 9b-G: definicion de bloque exportada por FFI. `props` serializado
/// `k=v,k=v` ordenado por k (determinista); vacio si el estado no tiene
/// Properties. (El overworld real usa 11 result_state con Properties -
/// descartarlos rompia la paridad al aplicar.)
#[derive(Debug, Clone)]
pub struct BlockDef {
    pub name: std::ffi::CString,
    pub props: std::ffi::CString,
}

#[derive(Debug, Clone)]
pub struct Program {
    pub code: Vec<Instr>,
    pub conds: Vec<IRCondition>,
    /// Defs de gradiente indexados por IRCondition::VerticalGradientCheck.gradient_id.
    pub gradients: Vec<GradientDef>,
    /// Defs de bloque indexados por Emit(block_id) -> out[] del batch.
    /// Densos 0..len-1; len <= 255 (out[] es u8; compile falla si se excede).
    pub blocks: Vec<BlockDef>,
    /// Nombres de ruido por noise_id (dense) -> Java llena noiseBuf[i*256+x+z*16].
    pub noise_names: Vec<std::ffi::CString>,
}

/// Aplana un IR a bytecode plano con patch de saltos.
///
/// Semantica preservada exacta del evaluador de arbol:
/// - Sequence: concatena; un item que falla cae al siguiente (natural).
/// - Branch con else: Test -> else; then que falla -> Jump fin; else que falla
///   cae al fin (natural). NOTA: si cond=true y then falla, NO se evalua else
///   (igual que el arbol: devuelve None sin probar el else).
/// - Branch sin else: Test salta al fin si cond=false.
/// - UnrolledLoop: concatena body count veces (primer Some gana).
/// - Nop: nada (caida natural).
pub fn compile_program(ir: &IRNode) -> Program {
    let mut code = Vec::new();
    let mut conds = Vec::new();
    emit(ir, &mut code, &mut conds);
    code.push(Instr::End);
    Program { code, conds, gradients: Vec::new(), blocks: Vec::new(), noise_names: Vec::new() }
}

fn emit(node: &IRNode, code: &mut Vec<Instr>, conds: &mut Vec<IRCondition>) {
    match node {
        IRNode::Block { block_id } => code.push(Instr::Emit(*block_id)),
        IRNode::Nop => {}
        IRNode::Sequence { instructions } => {
            for instr in instructions {
                emit(instr, code, conds);
            }
        }
        IRNode::UnrolledLoop { count, body } => {
            for _ in 0..*count {
                emit(body, code, conds);
            }
        }
        IRNode::Branch { condition, then_branch, else_branch } => {
            let ci = conds.len() as u32;
            conds.push(condition.clone());

            let test_pos = code.len();
            code.push(Instr::Test(ci, 0)); // offset se parchea abajo

            emit(then_branch, code, conds);

            match else_branch {
                Some(else_branch) => {
                    // then fallo (si Emit retorno, no llegamos aqui) ->
                    // saltar sobre el else al fin del branch.
                    let jmp_pos = code.len();
                    code.push(Instr::Jump(0)); // offset se parchea abajo

                    let else_pos = code.len();
                    emit(else_branch, code, conds);

                    let end_pos = code.len();
                    code[test_pos] = Instr::Test(ci, (else_pos as i32) - (test_pos as i32));
                    code[jmp_pos] = Instr::Jump((end_pos as i32) - (jmp_pos as i32));
                }
                None => {
                    let end_pos = code.len();
                    code[test_pos] = Instr::Test(ci, (end_pos as i32) - (test_pos as i32));
                }
            }
        }
    }
}

/// Rust IR - Representacion intermedia optimizada
#[derive(Debug, Clone)]
pub enum IRNode {
    /// Colocar un bloque
    Block {
        block_id: u16,
    },
    /// Secuencia de instrucciones
    Sequence {
        instructions: Vec<IRNode>,
    },
    /// Condicional con rama verdadera y falsa
    Branch {
        condition: IRCondition,
        then_branch: Box<IRNode>,
        else_branch: Option<Box<IRNode>>,
    },
    /// Loop unrolled para batch operations
    UnrolledLoop {
        count: usize,
        body: Box<IRNode>,
    },
    /// No-op (optimizado away)
    Nop,
}

/// Condiciones en IR
#[derive(Debug, Clone)]
pub enum IRCondition {
    /// Comparacion de ruido
    NoiseThreshold {
        noise_id: u16,
        min_threshold: f64,
        max_threshold: f64,
    },
    /// Comparacion de bioma
    BiomeCheck {
        biome_ids: Vec<u16>,
    },
    /// Comparacion de profundidad de piedra (vanilla StoneDepthCheck)
    StoneDepthCheck {
        offset: i32,
        add_surface_depth: bool,
        secondary_depth_range: i32,
        /// surface_type == "minecraft:ceiling" (vanilla: CaveSurface.CEILING
        /// usa stoneDepthBelow en vez de stoneDepthAbove)
        ceiling: bool,
    },
    /// Comparacion de gradiente vertical
    VerticalGradientCheck {
        gradient_id: u16,
    },
    /// AbovePreliminarySurface vanilla: blockY >= minSurfaceLevel
    AbovePreliminary,
    /// Comparacion de Y (anchor ya resuelto a Y absoluto, ver VerticalAnchorSpec)
    YAboveCheck {
        anchor_y: i32,
        surface_depth_multiplier: i32,
        add_stone_depth: bool,
    },
    /// Comparacion de agua
    WaterCheck {
        offset: i32,
        surface_depth_multiplier: i32,
        add_stone_depth: bool,
    },
    /// Condicion de temperatura
    TemperatureCheck,
    /// Condicion de pendiente
    SteepCheck,
    /// Condicion de agujero
    HoleCheck,
    /// Negacion de condicion
    Not {
        condition: Box<IRCondition>,
    },
    /// Condicion siempre verdadera
    True,
    /// Condicion siempre falsa
    False,
}

/// Compilador AST -> IR
pub struct Compiler {
    /// Mapa de bloque (nombre + props serializadas) a IDs densos 0..len-1
    pub block_ids: HashMap<String, u16>,
    /// Mapa de nombres de ruido a IDs densos 0..len-1 (stride noise_id*256)
    pub noise_ids: HashMap<String, u16>,
    /// Mapa de nombres de gradiente a IDs
    pub gradient_ids: HashMap<String, u16>,
    /// Mapa de nombres de bioma a IDs
    pub biome_ids: HashMap<String, u16>,
    /// Contador interno de biomas (con biome_map_mode los ids vienen del caller)
    pub biome_next: u16,
    /// Fase 9b: defs de gradiente (nombre + anchors resueltos) por id.
    pub gradient_defs: Vec<GradientDef>,
    /// Fase 9b-G: defs de bloque densos con Properties (FFI -> BlockState de MC).
    pub block_defs: Vec<BlockDef>,
    /// Fase 9b-G: nombres de ruido densos (FFI -> NormalNoise de RandomState).
    pub noise_defs: Vec<std::ffi::CString>,
    /// Fase 9b: si se proveyo un mapa bioma (nombre -> registry id de MC),
    /// los ids vienen del llamador y un nombre ausente = error de compilacion.
    pub biome_map_mode: bool,
    /// Fase 9b: bioma en la regla ausente del mapa -> compile_rules devuelve 0.
    pub failed: bool,
}

impl Compiler {
    pub fn new() -> Self {
        Compiler {
            block_ids: HashMap::new(),
            noise_ids: HashMap::new(),
            gradient_ids: HashMap::new(),
            biome_ids: HashMap::new(),
            biome_next: 0,
            gradient_defs: Vec::new(),
            block_defs: Vec::new(),
            noise_defs: Vec::new(),
            biome_map_mode: false,
            failed: false,
        }
    }

    /// Fase 9b: modo mapa de biomas (Java pasa {nombre: registry_id} de MC).
    pub fn with_biome_map(map: HashMap<String, u16>) -> Self {
        let mut c = Self::new();
        c.biome_map_mode = true;
        c.biome_ids = map;
        c
    }

    /// Transfiere las tablas densas al Program (FFI: Java las expone a
    /// BlockState/NormalNoise/PositionalRandomFactory).
    pub fn take_tables(&mut self) -> (Vec<GradientDef>, Vec<BlockDef>, Vec<std::ffi::CString>) {
        (
            std::mem::take(&mut self.gradient_defs),
            std::mem::take(&mut self.block_defs),
            std::mem::take(&mut self.noise_defs),
        )
    }

    /// Compilar AST a IR
    pub fn compile(&mut self, ast: &RuleNode) -> IRNode {
        self.compile_rule(ast)
    }

    /// Compilar nodo de regla a IR
    fn compile_rule(&mut self, node: &RuleNode) -> IRNode {
        match node {
            RuleNode::Block { block_name, block_properties } => {
                let block_id = self.get_or_create_block_id(block_name, block_properties);
                IRNode::Block { block_id }
            }
            RuleNode::Sequence { rules } => {
                let mut instructions = Vec::new();
                for rule in rules {
                    let ir = self.compile_rule(rule);
                    // Optimizacion: eliminar NOPs
                    if !matches!(ir, IRNode::Nop) {
                        instructions.push(ir);
                    }
                }
                IRNode::Sequence { instructions }
            }
            RuleNode::Condition { condition, then_run } => {
                let ir_condition = self.compile_condition(condition);
                let then_branch = Box::new(self.compile_rule(then_run));

                // Optimizacion: constant folding
                match &ir_condition {
                    IRCondition::True => return *then_branch,
                    IRCondition::False => return IRNode::Nop,
                    _ => {}
                }

                IRNode::Branch {
                    condition: ir_condition,
                    then_branch,
                    else_branch: None,
                }
            }
            RuleNode::Bandlands => {
                // Bandlands es un caso especial, por ahora NOP
                // TODO: implementar logica de bandlands
                IRNode::Nop
            }
        }
    }

    /// Compilar condicion a IR
    fn compile_condition(&mut self, node: &ConditionNode) -> IRCondition {
        match node {
            ConditionNode::StoneDepth {
                offset,
                add_surface_depth,
                secondary_depth_range,
                surface_type,
            } => IRCondition::StoneDepthCheck {
                offset: *offset,
                add_surface_depth: *add_surface_depth,
                secondary_depth_range: *secondary_depth_range,
                // Vanilla: surface_type == "minecraft:ceiling" -> usa stoneDepthBelow
                ceiling: surface_type == "minecraft:ceiling",
            },
            ConditionNode::AbovePreliminarySurface => {
                // Vanilla: blockY >= minSurfaceLevel (NO constante true - el
                // fold anterior a IRCondition::True era incorrecto).
                IRCondition::AbovePreliminary
            }
            ConditionNode::Biome { biomes } => {
                let mut biome_id_list = Vec::new();
                for biome in biomes {
                    if self.biome_map_mode && !self.biome_ids.contains_key(biome) {
                        // Modo mapa: un bioma de la regla ausente del mapa de MC
                        // no tiene id fiable -> compilacion invalida (caller
                        // cae a vanilla) en vez de un id inventado.
                        self.failed = true;
                    }
                    let id = self.get_or_create_biome_id(biome);
                    biome_id_list.push(id);
                }
                IRCondition::BiomeCheck {
                    biome_ids: biome_id_list,
                }
            }
            ConditionNode::NoiseThreshold {
                noise,
                min_threshold,
                max_threshold,
            } => {
                let noise_id = self.get_or_create_noise_id(noise);
                IRCondition::NoiseThreshold {
                    noise_id,
                    min_threshold: *min_threshold,
                    max_threshold: *max_threshold,
                }
            }
            ConditionNode::VerticalGradient {
                random_name,
                true_at_and_below,
                false_at_and_above,
            } => {
                // Fase 9b: resolver anchors a Y absoluto una vez (vanilla
                // VerticalAnchor.apply con defaults overworld - igual que y_above).
                let i = true_at_and_below.resolve_y(WORLD_MIN_Y, WORLD_GEN_DEPTH);
                let j = false_at_and_above.resolve_y(WORLD_MIN_Y, WORLD_GEN_DEPTH);
                let gradient_id = self.get_or_create_gradient_id(random_name, i, j);
                IRCondition::VerticalGradientCheck { gradient_id }
            }
            ConditionNode::YAbove {
                anchor,
                surface_depth_multiplier,
                add_stone_depth,
            } => IRCondition::YAboveCheck {
                // Resolucion vanilla una vez por dimension (VerticalAnchor.apply):
                // con defaults overworld min_y=-64, gen_depth=384. Dimensiones
                // custom requieren compile_rules_ctx (Fase 9b, pendiente).
                anchor_y: anchor.resolve_y(WORLD_MIN_Y, WORLD_GEN_DEPTH),
                surface_depth_multiplier: *surface_depth_multiplier,
                add_stone_depth: *add_stone_depth,
            },
            ConditionNode::Water {
                offset,
                surface_depth_multiplier,
                add_stone_depth,
            } => IRCondition::WaterCheck {
                offset: *offset,
                surface_depth_multiplier: *surface_depth_multiplier,
                add_stone_depth: *add_stone_depth,
            },
            ConditionNode::Temperature => IRCondition::TemperatureCheck,
            ConditionNode::Steep => IRCondition::SteepCheck,
            ConditionNode::Hole => IRCondition::HoleCheck,
            ConditionNode::True => IRCondition::True,
            ConditionNode::False => IRCondition::False,
            ConditionNode::Not { invert } => {
                let inner = self.compile_condition(invert);
                // Optimizacion: doble negacion
                match inner {
                    IRCondition::True => IRCondition::False,
                    IRCondition::False => IRCondition::True,
                    _ => IRCondition::Not {
                        condition: Box::new(inner),
                    },
                }
            }
        }
    }

    /// Serializa props de forma DETERMINISTA (claves ordenadas): `k=v,k=v`.
    /// Se usa como clave del mapa y como exportacion FFI (Java lo reconstruye
    /// con StateDefinition.trySetValue).
    fn serialize_props(name: &str, props: &HashMap<String, String>) -> String {
        if props.is_empty() {
            return name.to_string();
        }
        let mut keys: Vec<&String> = props.keys().collect();
        keys.sort();
        let mut s = String::from(name);
        s.push('|');
        for (i, k) in keys.iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            s.push_str(k);
            s.push('=');
            s.push_str(&props[*k]);
        }
        s
    }

    /// Obtener o crear ID de bloque (denso; clave = nombre + Properties).
    /// Fase 9b-G: las Properties van en el def (11 result_state del overworld
    /// real los usan) y los ids densos permiten exportar la tabla por FFI.
    fn get_or_create_block_id(&mut self, name: &str, props: &HashMap<String, String>) -> u16 {
        let key = Self::serialize_props(name, props);
        if let Some(&id) = self.block_ids.get(&key) {
            return id;
        }
        let id = self.block_defs.len() as u16;
        self.block_ids.insert(key.clone(), id);
        // props exportadas SIN el prefijo "nombre|"
        let props_str = if props.is_empty() { String::new() } else {
            key[key.find('|').map(|p| p + 1).unwrap_or(0)..].to_string()
        };
        self.block_defs.push(BlockDef {
            name: std::ffi::CString::new(name).unwrap_or_default(),
            props: std::ffi::CString::new(props_str).unwrap_or_default(),
        });
        id
    }

    /// Obtener o crear ID de ruido (denso 0-based: el stride noise_id*256 del
    /// contrato FFI lo exige; con el next_id compartido los ids de la regla
    /// overworld real NO empezaban en 0 - hallazgo G1).
    fn get_or_create_noise_id(&mut self, name: &str) -> u16 {
        if let Some(&id) = self.noise_ids.get(name) {
            return id;
        }
        let id = self.noise_defs.len() as u16;
        self.noise_ids.insert(name.to_string(), id);
        self.noise_defs.push(std::ffi::CString::new(name).unwrap_or_default());
        id
    }

    /// Obtener o crear ID de gradiente.
    ///
    /// El id es el INDICE en `gradient_defs` (0-based, espacio propio): lo usa el
    /// runtime para los anchors y Java para indexar sus `PositionalRandomFactory`
    /// via FFI `gradient_count`/`gradient_name_at`. (Nota P6b: blocks/noise/biomes
    /// comparten `next_id` - para noise eso rompe el stride noise_id*256 con mas de
    /// un id asignado; documentado en ADR 0009 como hallazgo pendiente G2.)
    fn get_or_create_gradient_id(&mut self, name: &str, true_below: i32, false_above: i32) -> u16 {
        if let Some(&id) = self.gradient_ids.get(name) {
            return id;
        }
        let id = self.gradient_defs.len() as u16;
        self.gradient_ids.insert(name.to_string(), id);
        self.gradient_defs.push(GradientDef {
            name: std::ffi::CString::new(name).unwrap_or_default(),
            true_below,
            false_above,
        });
        id
    }

    /// Obtener o crear ID de bioma (espacio interno propio denso; en modo
    /// biome_map los ids vienen del registry de MC y solo se reutilizan).
    fn get_or_create_biome_id(&mut self, name: &str) -> u16 {
        if let Some(&id) = self.biome_ids.get(name) {
            return id;
        }
        let id = self.biome_next;
        self.biome_next += 1;
        self.biome_ids.insert(name.to_string(), id);
        id
    }

    /// Obtener estadisticas del compilador
    pub fn stats(&self) -> CompilerStats {
        CompilerStats {
            block_count: self.block_ids.len(),
            noise_count: self.noise_ids.len(),
            gradient_count: self.gradient_ids.len(),
            biome_count: self.biome_ids.len(),
        }
    }
}

/// Estadisticas del compilador
#[derive(Debug)]
pub struct CompilerStats {
    pub block_count: usize,
    pub noise_count: usize,
    pub gradient_count: usize,
    pub biome_count: usize,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parser::RuleParser;

    #[test]
    fn test_compile_block() {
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

        match ir {
            IRNode::Block { block_id } => {
                assert_eq!(block_id, 0);
            }
            _ => panic!("Expected Block"),
        }
    }

    #[test]
    fn test_compile_sequence() {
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

        match ir {
            IRNode::Sequence { instructions } => {
                assert_eq!(instructions.len(), 2);
            }
            _ => panic!("Expected Sequence"),
        }
    }

    #[test]
    fn test_compile_condition() {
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

        // Fase 9: AbovePreliminarySurface YA NO se pliega a True (vanilla es
        // blockY >= minSurfaceLevel, depende del dato) -> queda como Branch.
        match ir {
            IRNode::Branch { condition, .. } => {
                assert!(matches!(condition, crate::compiler::IRCondition::AbovePreliminary));
            }
            _ => panic!("Expected Branch (AbovePreliminary es condicion real)"),
        }
    }

    #[test]
    fn test_compile_not_true() {
        let json = r#"{
            "type": "minecraft:condition",
            "if_true": {
                "type": "minecraft:not",
                "invert": {
                    "type": "minecraft:true"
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

        // NOT True = False -> Nop (fold de doble negacion preservado con True literal)
        match ir {
            IRNode::Nop => {}
            _ => panic!("Expected Nop (optimized from NOT True)"),
        }
    }

    #[test]
    fn test_compiler_stats() {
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
                            "Name": "minecraft:dirt"
                        }
                    }
                }
            ]
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        let mut compiler = Compiler::new();
        compiler.compile(&ast);

        let stats = compiler.stats();
        assert_eq!(stats.block_count, 2);
        assert_eq!(stats.noise_count, 1);
    }
}

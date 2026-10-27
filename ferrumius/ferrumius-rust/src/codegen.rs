// Ferrumius - Codegen: IR -> Rust codigo optimizado
// Fase 3: Generacion de codigo Rust desde IR

use crate::compiler::{Compiler, IRCondition, IRNode};
use std::collections::HashMap;

/// Codegen: genera codigo Rust desde IR
pub struct CodeGenerator {
    /// Mapa de IDs a nombres de bloque
    block_names: HashMap<u16, String>,
    /// Mapa de IDs a nombres de ruido
    noise_names: HashMap<u16, String>,
    /// Mapa de IDs a nombres de gradiente
    gradient_names: HashMap<u16, String>,
    /// Mapa de IDs a nombres de bioma
    biome_names: HashMap<u16, String>,
    /// Contador de labels
    label_counter: usize,
}

impl CodeGenerator {
    pub fn new(compiler: &Compiler) -> Self {
        CodeGenerator {
            block_names: compiler.block_ids.iter().map(|(k, v)| (*v, k.clone())).collect(),
            noise_names: compiler.noise_ids.iter().map(|(k, v)| (*v, k.clone())).collect(),
            gradient_names: compiler.gradient_ids.iter().map(|(k, v)| (*v, k.clone())).collect(),
            biome_names: compiler.biome_ids.iter().map(|(k, v)| (*v, k.clone())).collect(),
            label_counter: 0,
        }
    }

    /// Generar codigo Rust desde IR
    pub fn generate(&mut self, ir: &IRNode) -> String {
        let mut code = String::new();
        code.push_str("// Ferrumius generated code - DO NOT EDIT\n");
        code.push_str("// Auto-generated from SurfaceRules.RuleSource\n\n");

        // Generar funcion principal
        code.push_str("pub fn try_apply_surface_rule(\n");
        code.push_str("    ctx: &mut SurfaceRuleContext,\n");
        code.push_str("    x: i32,\n");
        code.push_str("    y: i32,\n");
        code.push_str("    z: i32,\n");
        code.push_str(") -> Option<u16> {\n");

        // Generar cuerpo
        let body = self.generate_node(ir);
        code.push_str(&body);

        code.push_str("    None\n");
        code.push_str("}\n");

        code
    }

    /// Generar codigo para un nodo IR
    fn generate_node(&mut self, node: &IRNode) -> String {
        match node {
            IRNode::Block { block_id } => {
                let block_name = self.block_names.get(block_id)
                    .cloned()
                    .unwrap_or_else(|| format!("block_{}", block_id));
                format!("    return Some({}); // {}\n", block_id, block_name)
            }
            IRNode::Sequence { instructions } => {
                let mut code = String::new();
                for instr in instructions {
                    code.push_str(&self.generate_node(instr));
                }
                code
            }
            IRNode::Branch { condition, then_branch, else_branch } => {
                let cond_code = self.generate_condition(condition);
                let then_code = self.generate_node(then_branch);

                let mut code = format!("    if {} {{\n", cond_code);
                code.push_str(&then_code);

                if let Some(else_branch) = else_branch {
                    let else_code = self.generate_node(else_branch);
                    code.push_str("    } else {\n");
                    code.push_str(&else_code);
                }

                code.push_str("    }\n");
                code
            }
            IRNode::UnrolledLoop { count, body } => {
                let body_code = self.generate_node(body);
                let mut code = format!("    for _ in 0..{} {{\n", count);
                code.push_str(&body_code);
                code.push_str("    }\n");
                code
            }
            IRNode::Nop => String::new(),
        }
    }

    /// Generar codigo para una condicion IR
    fn generate_condition(&mut self, condition: &IRCondition) -> String {
        match condition {
            IRCondition::NoiseThreshold { noise_id, min_threshold, max_threshold } => {
                let noise_name = self.noise_names.get(noise_id)
                    .cloned()
                    .unwrap_or_else(|| format!("noise_{}", noise_id));
                format!("ctx.noise_value({}) >= {} && ctx.noise_value({}) <= {}",
                    noise_name, min_threshold, noise_name, max_threshold)
            }
            IRCondition::BiomeCheck { biome_ids } => {
                let biome_checks: Vec<String> = biome_ids.iter()
                    .map(|id| {
                        let biome_name = self.biome_names.get(id)
                            .cloned()
                            .unwrap_or_else(|| format!("biome_{}", id));
                        format!("ctx.check_biome(&[{}])", biome_name)
                    })
                    .collect();
                biome_checks.join(" || ")
            }
            IRCondition::StoneDepthCheck { offset, add_surface_depth, secondary_depth_range, ceiling } => {
                format!("ctx.check_stone_depth({}, {}, {}, {})",
                    offset, add_surface_depth, secondary_depth_range, ceiling)
            }
            IRCondition::VerticalGradientCheck { gradient_id } => {
                let gradient_name = self.gradient_names.get(gradient_id)
                    .cloned()
                    .unwrap_or_else(|| format!("gradient_{}", gradient_id));
                format!("ctx.check_vertical_gradient({})", gradient_name)
            }
            IRCondition::YAboveCheck { anchor_y, surface_depth_multiplier, add_stone_depth } => {
                format!("ctx.check_y_above({}, {}, {})",
                    anchor_y, surface_depth_multiplier, add_stone_depth)
            }
            IRCondition::WaterCheck { offset, surface_depth_multiplier, add_stone_depth } => {
                format!("ctx.check_water({}, {}, {})",
                    offset, surface_depth_multiplier, add_stone_depth)
            }
            IRCondition::TemperatureCheck => "ctx.check_temperature()".to_string(),
            IRCondition::SteepCheck => "ctx.check_steep()".to_string(),
            IRCondition::HoleCheck => "ctx.check_hole()".to_string(),
            IRCondition::AbovePreliminary => "ctx.check_above_preliminary()".to_string(),
            IRCondition::Not { condition } => {
                let inner = self.generate_condition(condition);
                format!("!({})", inner)
            }
            IRCondition::True => "true".to_string(),
            IRCondition::False => "false".to_string(),
        }
    }

    /// Generar estadisticas del codegen
    pub fn stats(&self) -> CodegenStats {
        CodegenStats {
            block_count: self.block_names.len(),
            noise_count: self.noise_names.len(),
            gradient_count: self.gradient_names.len(),
            biome_count: self.biome_names.len(),
        }
    }
}

/// Estadisticas del codegen
#[derive(Debug)]
pub struct CodegenStats {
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
    fn test_codegen_block() {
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

        let mut codegen = CodeGenerator::new(&compiler);
        let code = codegen.generate(&ir);

        assert!(code.contains("try_apply_surface_rule"));
        assert!(code.contains("return Some(0)"));
    }

    #[test]
    fn test_codegen_sequence() {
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

        let mut codegen = CodeGenerator::new(&compiler);
        let code = codegen.generate(&ir);

        assert!(code.contains("return Some(0)"));
        assert!(code.contains("return Some(1)"));
    }

    #[test]
    fn test_codegen_condition() {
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

        let mut codegen = CodeGenerator::new(&compiler);
        let code = codegen.generate(&ir);

        // Fase 9: AbovePreliminarySurface YA NO se pliega (vanilla: y >= min)
        // -> queda como branch con check_above_preliminary
        assert!(code.contains("if "));
        assert!(code.contains("check_above_preliminary"));
        assert!(code.contains("return Some(0)"));
    }

    #[test]
    fn test_codegen_noise_threshold() {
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

        let mut codegen = CodeGenerator::new(&compiler);
        let code = codegen.generate(&ir);

        assert!(code.contains("if "));
        assert!(code.contains("noise_value"));
        // Fase 9b-G: ids densos -> stone (primer bloque) = 0; el ruido vive en
        // su propio espacio y ya no desplaza los ids de bloque.
        assert!(code.contains("Some(0)"));
    }

    #[test]
    fn test_codegen_stats() {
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
        let ir = compiler.compile(&ast);

        let mut codegen = CodeGenerator::new(&compiler);
        codegen.generate(&ir);

        let stats = codegen.stats();
        assert_eq!(stats.block_count, 2);
        assert_eq!(stats.noise_count, 1);
    }
}

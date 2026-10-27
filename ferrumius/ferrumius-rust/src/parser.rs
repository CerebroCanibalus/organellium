// Ferrumius - Parser de SurfaceRules.RuleSource a AST
// Fase 1: Parser de RuleSource

use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// AST de SurfaceRules.RuleSource
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum RuleNode {
    Block {
        block_name: String,
        block_properties: HashMap<String, String>,
    },
    Sequence {
        rules: Vec<RuleNode>,
    },
    Condition {
        condition: ConditionNode,
        then_run: Box<RuleNode>,
    },
    Bandlands,
}

/// Condiciones de SurfaceRules
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum ConditionNode {
    StoneDepth {
        offset: i32,
        add_surface_depth: bool,
        secondary_depth_range: i32,
        surface_type: String,
    },
    AbovePreliminarySurface,
    Biome {
        biomes: Vec<String>,
    },
    NoiseThreshold {
        noise: String,
        min_threshold: f64,
        max_threshold: f64,
    },
    VerticalGradient {
        random_name: String,
        true_at_and_below: VerticalAnchorSpec,
        false_at_and_above: VerticalAnchorSpec,
    },
    /// Anchor vertical de vanilla (VerticalAnchor.java): absolute / above_bottom / below_top.
    /// Fase 9: se resuelve en evaluacion con min_y/gen_depth del mundo.
    YAbove {
        anchor: VerticalAnchorSpec,
        surface_depth_multiplier: i32,
        add_stone_depth: bool,
    },
    Water {
        offset: i32,
        surface_depth_multiplier: i32,
        add_stone_depth: bool,
    },
    Temperature,
    Steep,
    Hole,
    Not {
        invert: Box<ConditionNode>,
    },
    /// Extension interna (no vanilla): constantes para constant folding.
    True,
    False,
}

/// VerticalAnchor (vanilla): absolute(y) | above_bottom(offset) | below_top(offset).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub enum VerticalAnchorSpec {
    #[serde(rename = "absolute")]
    Absolute(i32),
    #[serde(rename = "above_bottom")]
    AboveBottom(i32),
    #[serde(rename = "below_top")]
    BelowTop(i32),
}

impl VerticalAnchorSpec {
    /// Resolucion vanilla (VerticalAnchor.java): Absolute -> y;
    /// AboveBottom -> min_y + offset; BelowTop -> gen_depth - 1 + min_y - offset.
    pub fn resolve_y(&self, min_y: i32, gen_depth: i32) -> i32 {
        match self {
            VerticalAnchorSpec::Absolute(y) => *y,
            VerticalAnchorSpec::AboveBottom(offset) => min_y + offset,
            VerticalAnchorSpec::BelowTop(offset) => gen_depth - 1 + min_y - offset,
        }
    }
}

/// Parser de RuleSource JSON a AST
pub struct RuleParser {
    pub noise_ids: Vec<String>,
    pub gradient_ids: Vec<String>,
    pub block_names: Vec<String>,
}

impl RuleParser {
    pub fn new() -> Self {
        RuleParser {
            noise_ids: Vec::new(),
            gradient_ids: Vec::new(),
            block_names: Vec::new(),
        }
    }

    /// Parsear JSON string a AST
    pub fn parse(&mut self, json: &str) -> Result<RuleNode, String> {
        let value: serde_json::Value = serde_json::from_str(json)
            .map_err(|e| format!("JSON parse error: {}", e))?;

        self.parse_rule(&value)
    }

    /// Parsear un nodo de regla
    fn parse_rule(&mut self, value: &serde_json::Value) -> Result<RuleNode, String> {
        let obj = value.as_object()
            .ok_or("Rule must be an object")?;

        let rule_type = obj.get("type")
            .and_then(|v| v.as_str())
            .ok_or("Rule must have a type")?;

        match rule_type {
            "minecraft:block" => self.parse_block(obj),
            "minecraft:sequence" => self.parse_sequence(value),
            "minecraft:condition" => self.parse_condition(value),
            "minecraft:bandlands" => Ok(RuleNode::Bandlands),
            _ => Err(format!("Unknown rule type: {}", rule_type)),
        }
    }

    /// Parsear bloque
    fn parse_block(&mut self, obj: &serde_json::Map<String, serde_json::Value>) -> Result<RuleNode, String> {
        let result_state = obj.get("result_state")
            .ok_or("Block must have result_state")?;

        let block_name = result_state.get("Name")
            .and_then(|v| v.as_str())
            .ok_or("Block must have Name")?
            .to_string();

        self.block_names.push(block_name.clone());

        let mut properties = HashMap::new();
        if let Some(props) = result_state.get("Properties").and_then(|v| v.as_object()) {
            for (k, v) in props {
                properties.insert(k.clone(), v.as_str().unwrap_or("").to_string());
            }
        }

        Ok(RuleNode::Block {
            block_name,
            block_properties: properties,
        })
    }

    /// Parsear secuencia
    fn parse_sequence(&mut self, value: &serde_json::Value) -> Result<RuleNode, String> {
        let sequence = value.get("sequence")
            .and_then(|v| v.as_array())
            .ok_or("Sequence must have sequence array")?;

        let mut rules = Vec::new();
        for rule in sequence {
            rules.push(self.parse_rule(rule)?);
        }

        Ok(RuleNode::Sequence { rules })
    }

    /// Parsear condicion
    fn parse_condition(&mut self, value: &serde_json::Value) -> Result<RuleNode, String> {
        let if_true = value.get("if_true")
            .ok_or("Condition must have if_true")?;
        let then_run = value.get("then_run")
            .ok_or("Condition must have then_run")?;

        let condition = self.parse_condition_node(if_true)?;
        let then_run = Box::new(self.parse_rule(then_run)?);

        Ok(RuleNode::Condition {
            condition,
            then_run,
        })
    }

    /// Parsear nodo de condicion
    fn parse_condition_node(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let obj = value.as_object()
            .ok_or("Condition must be an object")?;

        let condition_type = obj.get("type")
            .and_then(|v| v.as_str())
            .ok_or("Condition must have a type")?;

        match condition_type {
            "minecraft:stone_depth" => self.parse_stone_depth(obj),
            "minecraft:above_preliminary_surface" => Ok(ConditionNode::AbovePreliminarySurface),
            "minecraft:biome" => self.parse_biome(value),
            "minecraft:noise_threshold" => self.parse_noise_threshold(value),
            "minecraft:vertical_gradient" => self.parse_vertical_gradient(value),
            "minecraft:y_above" => self.parse_y_above(value),
            "minecraft:water" => self.parse_water(value),
            "minecraft:temperature" => Ok(ConditionNode::Temperature),
            "minecraft:steep" => Ok(ConditionNode::Steep),
            "minecraft:hole" => Ok(ConditionNode::Hole),
            "minecraft:not" => self.parse_not(value),
            // Extension interna (no vanilla): constantes para constant folding.
            "minecraft:true" => Ok(ConditionNode::True),
            "minecraft:false" => Ok(ConditionNode::False),
            _ => Err(format!("Unknown condition type: {}", condition_type)),
        }
    }

    fn parse_stone_depth(&mut self, obj: &serde_json::Map<String, serde_json::Value>) -> Result<ConditionNode, String> {
        Ok(ConditionNode::StoneDepth {
            offset: obj.get("offset").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
            add_surface_depth: obj.get("add_surface_depth").and_then(|v| v.as_bool()).unwrap_or(false),
            secondary_depth_range: obj.get("secondary_depth_range").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
            surface_type: obj.get("surface_type").and_then(|v| v.as_str()).unwrap_or("").to_string(),
        })
    }

    fn parse_biome(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let biomes = value.get("biome_is")
            .and_then(|v| v.as_array())
            .ok_or("Biome must have biome_is array")?;

        let mut biome_names = Vec::new();
        for biome in biomes {
            if let Some(name) = biome.as_str() {
                biome_names.push(name.to_string());
            }
        }

        Ok(ConditionNode::Biome { biomes: biome_names })
    }

    fn parse_noise_threshold(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let noise = value.get("noise")
            .and_then(|v| v.as_str())
            .ok_or("NoiseThreshold must have noise")?
            .to_string();

        self.noise_ids.push(noise.clone());

        Ok(ConditionNode::NoiseThreshold {
            noise,
            min_threshold: value.get("min_threshold").and_then(|v| v.as_f64()).unwrap_or(0.0),
            max_threshold: value.get("max_threshold").and_then(|v| v.as_f64()).unwrap_or(1.0),
        })
    }

    fn parse_vertical_gradient(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let random_name = value.get("random_name")
            .and_then(|v| v.as_str())
            .ok_or("VerticalGradient must have random_name")?
            .to_string();

        self.gradient_ids.push(random_name.clone());

        // Fase 9b: vanilla resuelve ambos anchors a Y absoluto y despues hace
        // `if y <= i {true} else if y >= j {false} else {random < map(...)}`.
        // Antes se parseaban como string (as_str sobre objeto -> vacio) y el
        // rango se perdia: se evaluaba siempre en la rama "media".
        let true_below = Self::parse_anchor(
            value.get("true_at_and_below").ok_or("VerticalGradient must have true_at_and_below")?,
        )?;
        let false_above = Self::parse_anchor(
            value.get("false_at_and_above").ok_or("VerticalGradient must have false_at_and_above")?,
        )?;

        Ok(ConditionNode::VerticalGradient {
            random_name,
            true_at_and_below: true_below,
            false_at_and_above: false_above,
        })
    }

    /// Formato vanilla de VerticalAnchor: objeto {"absolute":63} |
    /// {"above_bottom":0} | {"below_top":0}. Fallback: string/number numerico.
    /// (Extraido de parse_y_above para reusarlo en gradientes - Fase 9b.)
    fn parse_anchor(anchor_val: &serde_json::Value) -> Result<VerticalAnchorSpec, String> {
        match anchor_val {
            serde_json::Value::Object(_) => serde_json::from_value::<VerticalAnchorSpec>(anchor_val.clone())
                .map_err(|e| format!("anchor invalido: {}", e)),
            serde_json::Value::String(s) => match s.parse::<i32>() {
                Ok(n) => Ok(VerticalAnchorSpec::Absolute(n)),
                Err(_) => Err(format!("anchor string no soportado: {}", s)),
            },
            serde_json::Value::Number(n) => Ok(VerticalAnchorSpec::Absolute(n.as_i64().unwrap_or(0) as i32)),
            _ => Err("anchor invalido".to_string()),
        }
    }

    fn parse_y_above(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let anchor_val = value.get("anchor")
            .ok_or("YAbove must have anchor")?;
        let anchor = Self::parse_anchor(anchor_val)?;
        Ok(ConditionNode::YAbove {
            anchor,
            surface_depth_multiplier: value.get("surface_depth_multiplier").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
            add_stone_depth: value.get("add_stone_depth").and_then(|v| v.as_bool()).unwrap_or(false),
        })
    }

    fn parse_water(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        Ok(ConditionNode::Water {
            offset: value.get("offset").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
            surface_depth_multiplier: value.get("surface_depth_multiplier").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
            add_stone_depth: value.get("add_stone_depth").and_then(|v| v.as_bool()).unwrap_or(false),
        })
    }

    fn parse_not(&mut self, value: &serde_json::Value) -> Result<ConditionNode, String> {
        let invert = value.get("invert")
            .ok_or("Not must have invert")?;

        let condition = self.parse_condition_node(invert)?;
        Ok(ConditionNode::Not {
            invert: Box::new(condition),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_block() {
        let json = r#"{
            "type": "minecraft:block",
            "result_state": {
                "Name": "minecraft:stone"
            }
        }"#;

        let mut parser = RuleParser::new();
        let ast = parser.parse(json).unwrap();

        match ast {
            RuleNode::Block { block_name, .. } => {
                assert_eq!(block_name, "minecraft:stone");
            }
            _ => panic!("Expected Block"),
        }
    }

    #[test]
    fn test_parse_sequence() {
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

        match ast {
            RuleNode::Sequence { rules } => {
                assert_eq!(rules.len(), 2);
            }
            _ => panic!("Expected Sequence"),
        }
    }

    #[test]
    fn test_parse_condition() {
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

        match ast {
            RuleNode::Condition { condition, .. } => {
                match condition {
                    ConditionNode::AbovePreliminarySurface => {}
                    _ => panic!("Expected AbovePreliminarySurface"),
                }
            }
            _ => panic!("Expected Condition"),
        }
    }
}

// Ferrumius - SIMD Noise Engine
// Fase 6: Evaluacion de noise en batch con SIMD

/// Tamano del batch SIMD (8 coordenadas a la vez)
const SIMD_WIDTH: usize = 8;

/// Perlin noise engine con SIMD
pub struct SimdNoiseEngine {
    /// Permutacion de Perlin (512 entradas)
    permutation: [u8; 512],
}

impl SimdNoiseEngine {
    pub fn new(seed: u64) -> Self {
        let mut permutation = [0u8; 512];
        let mut p = [0u8; 256];

        // Inicializar permutacion
        for i in 0..256 {
            p[i] = i as u8;
        }

        // Barajar con seed
        let mut state = seed;
        for i in (1..256).rev() {
            state = state.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            let j = ((state >> 33) as usize) % (i + 1);
            p.swap(i, j);
        }

        // Duplicar para overflow
        for i in 0..512 {
            permutation[i] = p[i & 255];
        }

        SimdNoiseEngine { permutation }
    }

    /// Evaluar Perlin noise para 8 coordenadas simultaneamente (SIMD)
    pub fn eval_perlin_8(&self, x: &[f64; 8], y: &[f64; 8], z: &[f64; 8]) -> [f64; 8] {
        let mut results = [0.0; 8];

        // Por ahora, evaluacion escalar (placeholder para SIMD real)
        // TODO: implementar con std::simd o core::arch
        for i in 0..8 {
            results[i] = self.eval_perlin_scalar(x[i], y[i], z[i]);
        }

        results
    }

    /// Evaluar Perlin noise para 1 coordenada (escalar)
    fn eval_perlin_scalar(&self, x: f64, y: f64, z: f64) -> f64 {
        let xi = x.floor() as i32 & 255;
        let yi = y.floor() as i32 & 255;
        let zi = z.floor() as i32 & 255;

        let xf = x - x.floor();
        let yf = y - y.floor();
        let zf = z - z.floor();

        let u = fade(xf);
        let v = fade(yf);
        let w = fade(zf);

        let a = self.permutation[xi as usize] as usize + yi as usize;
        let aa = self.permutation[a as usize] as usize + zi as usize;
        let ab = self.permutation[(a + 1) as usize] as usize + zi as usize;
        let b = self.permutation[(xi + 1) as usize] as usize + yi as usize;
        let ba = self.permutation[b as usize] as usize + zi as usize;
        let bb = self.permutation[(b + 1) as usize] as usize + zi as usize;

        let x1 = lerp(
            grad(self.permutation[aa as usize], xf, yf, zf),
            grad(self.permutation[ba as usize], xf - 1.0, yf, zf),
            u,
        );
        let x2 = lerp(
            grad(self.permutation[ab as usize], xf, yf - 1.0, zf),
            grad(self.permutation[bb as usize], xf - 1.0, yf - 1.0, zf),
            u,
        );

        lerp(x1, x2, v)
    }

    /// Evaluar noise en batch de 8 columnas
    pub fn eval_batch_8(&self, x: &[i32; 8], z: &[i32; 8], y: i32) -> [f64; 8] {
        let mut xf = [0.0; 8];
        let mut zf = [0.0; 8];
        let yf = y as f64;

        for i in 0..8 {
            xf[i] = x[i] as f64;
            zf[i] = z[i] as f64;
        }

        self.eval_perlin_8(&xf, &[yf; 8], &zf)
    }
}

/// Funcion de fade de Perlin
#[inline(always)]
fn fade(t: f64) -> f64 {
    t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
}

/// Funcion de interpolacion lineal
#[inline(always)]
fn lerp(a: f64, b: f64, t: f64) -> f64 {
    a + t * (b - a)
}

/// Funcion de gradiente de Perlin
#[inline(always)]
fn grad(hash: u8, x: f64, y: f64, z: f64) -> f64 {
    let h = hash & 15;
    let u = if h < 8 { x } else { y };
    let v = if h < 4 {
        y
    } else if h == 12 || h == 14 {
        x
    } else {
        z
    };
    (if (h & 1) == 0 { u } else { -u }) + (if (h & 2) == 0 { v } else { -v })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_perlin_scalar() {
        let engine = SimdNoiseEngine::new(12345);
        let value = engine.eval_perlin_scalar(0.5, 0.5, 0.5);
        assert!(value >= -1.0 && value <= 1.0);
    }

    #[test]
    fn test_perlin_8() {
        let engine = SimdNoiseEngine::new(12345);
        let x = [0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0];
        let y = [0.0; 8];
        let z = [0.0; 8];

        let results = engine.eval_perlin_8(&x, &y, &z);

        for i in 0..8 {
            assert!(results[i] >= -1.0 && results[i] <= 1.0);
        }
    }

    #[test]
    fn test_batch_8() {
        let engine = SimdNoiseEngine::new(12345);
        let x = [0, 1, 2, 3, 4, 5, 6, 7];
        let z = [0, 0, 0, 0, 0, 0, 0, 0];
        let y = 64;

        let results = engine.eval_batch_8(&x, &z, y);

        for i in 0..8 {
            assert!(results[i] >= -1.0 && results[i] <= 1.0);
        }
    }

    #[test]
    fn test_determinism() {
        let engine1 = SimdNoiseEngine::new(12345);
        let engine2 = SimdNoiseEngine::new(12345);

        let value1 = engine1.eval_perlin_scalar(0.5, 0.5, 0.5);
        let value2 = engine2.eval_perlin_scalar(0.5, 0.5, 0.5);

        assert_eq!(value1, value2);
    }

    #[test]
    fn test_different_seeds() {
        let engine1 = SimdNoiseEngine::new(12345);
        let engine2 = SimdNoiseEngine::new(54321);

        let value1 = engine1.eval_perlin_scalar(0.5, 0.5, 0.5);
        let value2 = engine2.eval_perlin_scalar(0.5, 0.5, 0.5);

        assert_ne!(value1, value2);
    }
}

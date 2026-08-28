// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.light;

/**
 * A block-emitted light source with an initial level (e.g. glowstone = 15,
 * torch = 14, lava = 15). Position is in block coordinates.
 */
public record LightSource(int x, int y, int z, int level) {
}

package team.visceral.organellium.engine.light;

/**
 * A block-emitted light source with an initial level (e.g. glowstone = 15,
 * torch = 14, lava = 15). Position is in block coordinates.
 */
// [DELTA] — Organellium Engine (F8): fuente de luz.
public record LightSource(int x, int y, int z, int level) {
}

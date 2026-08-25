/*
 * [DELTA] W-GPU G3a: PerlinNoise (octavas de ImprovedNoise) en OpenCL FP64.
 * Port exacto de net.minecraft.world.level.levelgen.synth.PerlinNoise.getValue
 * (yScale=0/yMax=0/false, el camino usado por noise() de 3 args y NormalNoise).
 *
 * REGLAS DE PARIDAD: FP_CONTRACT OFF, dot izq-a-der, lerp start+delta*(end-start),
 * wrap = v - lfloor(v/3.3554432E7 + 0.5)*3.3554432E7, acumulacion amps[i]*val*vlf
 * en ese orden exacto, skip de octava si amps[i]==0 (equivale al null de vanilla).
 */
#pragma OPENCL FP_CONTRACT OFF

__constant int GRAD[16][3] = {
        {1, 1, 0},
        {-1, 1, 0},
        {1, -1, 0},
        {-1, -1, 0},
        {1, 0, 1},
        {-1, 0, 1},
        {1, 0, -1},
        {-1, 0, -1},
        {0, 1, 1},
        {0, -1, 1},
        {0, 1, -1},
        {0, -1, -1},
        {1, 1, 0},
        {0, -1, 1},
        {-1, 1, 0},
        {0, -1, -1}
};

static int mth_floor(double v) {
    int i = (int)v;
    return v < (double)i ? i - 1 : i;
}

static double mth_lerp(double delta, double start, double end) {
    return start + delta * (end - start);
}

static double mth_smoothstep(double t) {
    return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}

static double grad_dot(int gidx, double x, double y, double z) {
    __constant int *g = GRAD[gidx & 15];
    return (double)g[0] * x + (double)g[1] * y + (double)g[2] * z;
}

/** PerlinNoise.wrap: v - lfloor(v/3.3554432E7 + 0.5) * 3.3554432E7 */
static double perlin_wrap(double v) {
    double f = floor(v / 33554432.0 + 0.5);
    return v - f * 33554432.0;
}

/**
 * Nucleo de ImprovedNoise.noise(x,y,z,0,0) con tabla/offsets explicitos.
 * (identico al kernel improved_noise.cl, refactorizado como funcion)
 */
static double improved_sample(__global const uchar *perm,
                              double xo, double yo, double zo,
                              double px, double py, double pz) {
    double d0 = px + xo;
    double d1 = py + yo;
    double d2 = pz + zo;
    int xi = mth_floor(d0);
    int yi = mth_floor(d1);
    int zi = mth_floor(d2);
    double dx = d0 - (double)xi;
    double dy = d1 - (double)yi;
    double dz = d2 - (double)zi;

    #define P(idx) ((int)perm[(idx) & 0xFF])
    int pi = P(xi);
    int pj = P(xi + 1);
    int pk = P(pi + yi);
    int pl = P(pi + yi + 1);
    int pi1 = P(pj + yi);
    int pj1 = P(pj + yi + 1);

    double g00 = grad_dot(P(pk + zi), dx, dy, dz);
    double g10 = grad_dot(P(pi1 + zi), dx - 1.0, dy, dz);
    double g01 = grad_dot(P(pl + zi), dx, dy - 1.0, dz);
    double g11 = grad_dot(P(pj1 + zi), dx - 1.0, dy - 1.0, dz);
    double g001 = grad_dot(P(pk + zi + 1), dx, dy, dz - 1.0);
    double g101 = grad_dot(P(pi1 + zi + 1), dx - 1.0, dy, dz - 1.0);
    double g011 = grad_dot(P(pl + zi + 1), dx, dy - 1.0, dz - 1.0);
    double g111 = grad_dot(P(pj1 + zi + 1), dx - 1.0, dy - 1.0, dz - 1.0);

    double sx = mth_smoothstep(dx);
    double sy = mth_smoothstep(dy);
    double sz = mth_smoothstep(dz);

    double z0 = mth_lerp(sy, mth_lerp(sx, g00, g10), mth_lerp(sx, g01, g11));
    double z1 = mth_lerp(sy, mth_lerp(sx, g001, g101), mth_lerp(sx, g011, g111));
    return mth_lerp(sz, z0, z1);
}

/**
 * PerlinNoise.getValue(x,y,z) completo.
 *
 * Layout de buffers:
 *   perms : numLevels * 256 bytes (tabla por nivel)
 *   oxys  : numLevels * 3 doubles (xo, yo, zo por nivel)
 *   amps  : numLevels doubles (amplitud por nivel)
 */
__kernel void perlin_noise(__global const double *xs,
                           __global const double *ys,
                           __global const double *zs,
                           __global const uchar *perms,
                           __global const double *oxys,
                           __global const double *amps,
                           const double lowestFreqInputFactor,
                           const double lowestFreqValueFactor,
                           const int numLevels,
                           __global double *out,
                           const int n) {
    int gid = get_global_id(0);
    if (gid >= n) return;

    double x = xs[gid];
    double y = ys[gid];
    double z = zs[gid];

    double acc = 0.0;
    double inf = lowestFreqInputFactor;
    double vlf = lowestFreqValueFactor;

    for (int i = 0; i < numLevels; ++i) {
        // vanilla: if (improvednoise != null) — los null corresponden a amplitud 0.
        if (amps[i] != 0.0) {
            __global const uchar *perm = perms + (long)i * 256;
            double val = improved_sample(perm,
                    oxys[i * 3 + 0], oxys[i * 3 + 1], oxys[i * 3 + 2],
                    perlin_wrap(x * inf),
                    perlin_wrap(y * inf),
                    perlin_wrap(z * inf));
            acc += amps[i] * val * vlf;
        }
        inf *= 2.0;
        vlf /= 2.0;
    }
    out[gid] = acc;
}

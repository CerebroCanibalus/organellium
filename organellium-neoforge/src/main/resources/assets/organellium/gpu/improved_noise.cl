/*
 * [DELTA] W-GPU G2: ImprovedNoise vanilla (MC 1.21.1 Mojang mappings) portado a
 * OpenCL C FP64. Gate: paridad BIT-EXACTA vs Java (Double.doubleToRawLongBits).
 *
 * REGLAS DE PARIDAD respeta en este archivo:
 * - FP_CONTRACT OFF: prohibe FMA contraction (cambia bits).
 * - dot(): suma izquierda-a-derecha como Java ((gx*x + gy*y) + gz*z).
 * - mth_lerp: start + delta*(end-start) EXACTAMENTE (no end - delta*(start-end)).
 * - mth_floor: formula vanilla (int cast + comparacion), no floor() nativo.
 * - Permutacion: int32 wraparound identico a Java (idx & 0xFF tras sumas que pueden desbordar).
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
        {1, 1, 0},   // vanilla repite entradas 12-15 (SimplexNoise.GRADIENT[12..15])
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

/**
 * ImprovedNoise.noise(x, y, z) con yScale=0/yMax=0 (camino usado por noise() de 3 args).
 * perm: tabla de permutacion vanilla (256 bytes, valores 0-255).
 */
__kernel void improved_noise(__global const double *xs,
                             __global const double *ys,
                             __global const double *zs,
                             __global const uchar *perm,
                             const double xo,
                             const double yo,
                             const double zo,
                             __global double *out,
                             const int n) {
    int gid = get_global_id(0);
    if (gid >= n) return;

    // ImprovedNoise.noise(x,y,z,0,0):
    double d0 = xs[gid] + xo;
    double d1 = ys[gid] + yo;
    double d2 = zs[gid] + zo;
    int xi = mth_floor(d0);
    int yi = mth_floor(d1);
    int zi = mth_floor(d2);
    double dx = d0 - (double)xi;
    double dy = d1 - (double)yi;
    double dz = d2 - (double)zi;
    // yScale==0 -> d6=0 -> y ajustada == dy original.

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

    // Mth.lerp3(sx, sy, sz, g00,g10,g01,g11, g001,g101,g011,g111)
    //   = lerp(sz, lerp2(sx,sy,g00,g10,g01,g11), lerp2(sx,sy,g001,g101,g011,g111))
    // Mth.lerp2(p,q,a,b,c,d) = lerp(q, lerp(p,a,b), lerp(p,c,d))
    double z0 = mth_lerp(sy, mth_lerp(sx, g00, g10), mth_lerp(sx, g01, g11));
    double z1 = mth_lerp(sy, mth_lerp(sx, g001, g101), mth_lerp(sx, g011, g111));
    out[gid] = mth_lerp(sz, z0, z1);
}

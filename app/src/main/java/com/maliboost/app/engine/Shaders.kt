package com.maliboost.app.engine

/**
 * GLSL ES 3.00 shaders. Everything is a fragment shader on purpose: Mali's
 * fragment pipeline is its strongest path and keeps us compatible down to
 * Bifrost/Midgard parts that have weak or missing compute support.
 * mediump (fp16) is used for colour/luma maths — Mali runs fp16 at double rate.
 */
object Shaders {

    const val VS = """#version 300 es
out highp vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

    /** SurfaceTexture (external OES) -> RGBA8 frame slot. */
    const val COPY_OES = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uSrc;
uniform highp mat4 uTexMatrix;
in highp vec2 vUv;
out vec4 o;
void main() {
    highp vec2 uv = (uTexMatrix * vec4(vUv, 0.0, 1.0)).xy;
    o = vec4(texture(uSrc, uv).rgb, 1.0);
}"""

    /** RGB -> luma, half resolution. One bilinear tap at the centre of a
     *  2x2 source block = free box filter. */
    const val LUMA = """#version 300 es
precision mediump float;
uniform sampler2D uSrc;
in highp vec2 vUv;
out vec4 o;
void main() {
    float y = dot(texture(uSrc, vUv).rgb, vec3(0.299, 0.587, 0.114));
    o = vec4(y);
}"""

    /** Luma pyramid level downsample (same bilinear box trick). */
    const val DOWN = """#version 300 es
precision mediump float;
uniform sampler2D uSrc;
in highp vec2 vUv;
out vec4 o;
void main() { o = vec4(texture(uSrc, vUv).r); }"""

    /**
     * Symmetric block matching, coarse-to-fine.
     * For a pixel p of the *in-between* frame we look for the motion v that
     * minimises |prev(p - v/2) - curr(p + v/2)|. Searching from the midpoint
     * means every output pixel gets a vector: no holes to fill later.
     * Vectors are stored in UV units so they are resolution independent.
     * Output: xy = vector, z = match cost (used as confidence later).
     */
    const val MOTION = """#version 300 es
precision highp float;
uniform mediump sampler2D uPrev;
uniform mediump sampler2D uCurr;
uniform sampler2D uPrior;     // coarser motion field (or unused)
uniform bool uHasPrior;
uniform vec2 uTexel;          // 1 / level size
uniform int uRadius;          // search radius in texels
in vec2 vUv;
out vec4 o;

mediump float sad(vec2 p, vec2 v) {
    mediump float s = 0.0;
    vec2 hv = 0.5 * v;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec2 q = p + vec2(float(x), float(y)) * uTexel;
            s += abs(texture(uPrev, q - hv).r - texture(uCurr, q + hv).r);
        }
    }
    return s * (1.0 / 9.0);
}

void main() {
    vec2 pred = uHasPrior ? texture(uPrior, vUv).xy : vec2(0.0);

    // Regulariser: small cost for straying from the predictor keeps the
    // field smooth in flat areas where every candidate matches equally well.
    const float LAMBDA = 0.004;

    vec2 best = vec2(0.0);
    float bestCost = sad(vUv, best) - 0.002;   // slight bias to zero: static HUDs stay sharp

    // Candidate set: predictor + neighbours' predictors (fixes object edges).
    if (uHasPrior) {
        vec2 c[5];
        c[0] = pred;
        c[1] = texture(uPrior, vUv + vec2( 2.0, 0.0) * uTexel).xy;
        c[2] = texture(uPrior, vUv + vec2(-2.0, 0.0) * uTexel).xy;
        c[3] = texture(uPrior, vUv + vec2(0.0,  2.0) * uTexel).xy;
        c[4] = texture(uPrior, vUv + vec2(0.0, -2.0) * uTexel).xy;
        for (int i = 0; i < 5; i++) {
            float cost = sad(vUv, c[i]);
            if (cost < bestCost) { bestCost = cost; best = c[i]; }
        }
    }

    // Local exhaustive refinement around the best candidate.
    vec2 centre = best;
    for (int dy = -uRadius; dy <= uRadius; dy++) {
        for (int dx = -uRadius; dx <= uRadius; dx++) {
            if (dx == 0 && dy == 0) continue;
            vec2 v = centre + vec2(float(dx), float(dy)) * uTexel;
            float cost = sad(vUv, v) + LAMBDA * length((v - pred) / uTexel);
            if (cost < bestCost) { bestCost = cost; best = v; }
        }
    }
    o = vec4(best, bestCost, 1.0);
}"""

    /** 3x3 vector median: kills isolated bad vectors without blurring edges. */
    const val SMOOTH = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uTexel;
in vec2 vUv;
out vec4 o;
void main() {
    vec4 s[9];
    int k = 0;
    for (int y = -1; y <= 1; y++)
        for (int x = -1; x <= 1; x++)
            s[k++] = texture(uSrc, vUv + vec2(float(x), float(y)) * uTexel);
    int bi = 4;
    float bd = 1e9;
    for (int i = 0; i < 9; i++) {
        float d = 0.0;
        for (int j = 0; j < 9; j++) d += length((s[i].xy - s[j].xy) / uTexel);
        if (d < bd) { bd = d; bi = i; }
    }
    o = vec4(s[bi].xy, s[4].z, 1.0);
}"""

    /**
     * Final in-between frame, drawn straight to the overlay window.
     * Warps both real frames toward time t and blends. Where the two warps
     * disagree (occlusion, bad vector) we fall back to the nearer frame
     * instead of blending — trades a tiny judder for no ghosting.
     */
    const val INTERP = """#version 300 es
precision mediump float;
uniform sampler2D uPrevC;
uniform sampler2D uCurrC;
uniform highp sampler2D uMotion;
uniform float uT;
in highp vec2 vUv;
out vec4 o;
void main() {
    highp vec4 m = texture(uMotion, vUv);
    highp vec2 v = m.xy;
    vec3 a = texture(uPrevC, vUv - uT * v).rgb;
    vec3 b = texture(uCurrC, vUv + (1.0 - uT) * v).rgb;
    vec3 c = mix(a, b, uT);
    float diff = dot(abs(a - b), vec3(0.3333));
    float k = max(smoothstep(0.06, 0.22, diff), smoothstep(0.05, 0.15, m.z));
    vec3 nearer = uT < 0.5 ? a : b;
    o = vec4(mix(c, nearer, k), 1.0);
}"""

    /** Plain blit for real frames. */
    const val BLIT = """#version 300 es
precision mediump float;
uniform sampler2D uSrc;
in highp vec2 vUv;
out vec4 o;
void main() { o = vec4(texture(uSrc, vUv).rgb, 1.0); }"""
}

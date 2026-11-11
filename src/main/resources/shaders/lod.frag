#version 140
in vec4 Color;
flat in vec4 Aux;
flat in uint Info;
in float FogFactor;
in vec3 APos;
in vec3 Rel;
in float ViewDepth;

uniform vec4 fogColor;
// 1 where a real chunk mesh exists (chunk coordinate mod 256).
uniform sampler2D mask;
uniform ivec2 anchorChunk;
uniform ivec2 camChunk;
uniform float realFar;
// Lit water surface under ice, and how much of the floor shows through water.
uniform vec3 iceWater;
uniform float waterTransmission;
// The block texture atlas, and per icon: rect (row 0), effective average (row 1), opaque average (row 2).
uniform sampler2D atlas;
uniform sampler2D icons;

out vec4 FragColor;

const float HOLE_BRIGHTNESS = 0.55;

void main()
{
    // Real water and ice are translucent: their LOD shows the floor as soon as they are drawn.
    bool water = (Info & ((1u << 18) | (1u << 24))) != 0u;
    // Derivatives first: they must not be taken after a discard.
    uint axis = (Info >> 16) & 3u;
    vec2 p = axis == 0u ? APos.xz : (axis == 1u ? vec2(APos.z, -APos.y) : vec2(APos.x, -APos.y));
    vec2 gx = dFdx(p), gy = dFdy(p);
    // look the mask up just inside the wall's own cell, not randomly either side.
    float inward = (Info & (1u << 19)) != 0u ? 0.05 : -0.05;
    vec2 maskPos = APos.xz + (axis == 1u ? vec2(inward, 0.0) : axis == 2u ? vec2(0.0, inward) : vec2(0.0));
    ivec2 chunk = ivec2(floor(maskPos / 16.0)) + anchorChunk;
    ivec2 d = abs(chunk - camChunk);
    float real = max(d.x, d.y) < 120 && ViewDepth < realFar ? texelFetch(mask, chunk & 255, 0).r : 0.0;
    bool masked = real > 0.75 || water && real > 0.25;

    vec3 col;
    if (masked) {
        // Real terrain covers this. Under water and ice keep the floor: they are blended over it, and the real
        // floor is often occlusion culled.
        if (!water)
            discard;
        col = Aux.rgb;
        // Real ice lies on real water. A view ray that leaves the real chunks before reaching that water (at their far
        // edge) gets it from here.
        if ((Info & (1u << 25)) != 0u && Rel.y < -0.01) {
            vec2 run = Rel.xz * (1.12 / -Rel.y);
            run *= min(1.0, 48.0 / max(length(run), 0.001));
            ivec2 below = ivec2(floor((APos.xz + run) / 16.0)) + anchorChunk;
            ivec2 bd = abs(below - camChunk);
            if (max(bd.x, bd.y) >= 120 || texelFetch(mask, below & 255, 0).r < 0.25)
                col = iceWater + waterTransmission * col;
        }
    } else {
        col = Color.rgb;
        int icon = int(Info & 0xFFFFu);
        if (icon > 0) {
            float texelsPerPixel = max(length(gx), length(gy)) * 16.0;
            float w = 1.0 - smoothstep(3.0, 12.0, texelsPerPixel);
            if (w > 0.0) {
                vec4 rect = texelFetch(icons, ivec2(icon, 0), 0);
                vec3 eff = texelFetch(icons, ivec2(icon, 1), 0).rgb;
                vec3 opq = texelFetch(icons, ivec2(icon, 2), 0).rgb;
                vec2 size = rect.zw - rect.xy;
                vec4 tex = textureGrad(atlas, rect.xy + fract(p) * size, gx * size, gy * size);
                vec3 texel = tex.a < 0.5 ? opq * HOLE_BRIGHTNESS : tex.rgb;
                vec3 detail = clamp(texel / max(eff, vec3(0.03)), 0.0, 2.0);
                col *= mix(vec3(1.0), detail, w);
            }
        }
    }
    FragColor = vec4(mix(fogColor.rgb, col, FogFactor), 1.0);
}

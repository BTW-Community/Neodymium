#version 140
in vec4 Color;
flat in vec4 Aux;
flat in uint Info;
in float FogFactor;
in vec3 APos;
in float ViewDepth;

uniform vec4 fogColor;
// 1 where a real (full detail) chunk mesh exists. Indexed by chunk coordinate mod 256.
uniform sampler2D mask;
uniform ivec2 anchorChunk;
uniform ivec2 camChunk;
// The real terrain's far clipping plane (view depth): real chunks are not visible past it.
uniform float realFar;
// The block texture atlas, and per icon: rect (row 0), effective average (row 1), opaque average (row 2).
uniform sampler2D atlas;
uniform sampler2D icons;

out vec4 FragColor;

const float HOLE_BRIGHTNESS = 0.55;

void main()
{
    bool water = (Info & (1u << 18)) != 0u;
    // Texture coordinates and their derivatives first (derivatives must not be taken after a discard).
    uint axis = (Info >> 16) & 3u;
    vec2 p = axis == 0u ? APos.xz : (axis == 1u ? vec2(APos.z, -APos.y) : vec2(APos.x, -APos.y));
    vec2 gx = dFdx(p), gy = dFdy(p);
    ivec2 chunk = ivec2(floor(APos.xz / 16.0)) + anchorChunk;
    ivec2 d = abs(chunk - camChunk);
    bool masked = max(d.x, d.y) < 120 && ViewDepth < realFar && texelFetch(mask, chunk & 255, 0).r > 0.5;

    vec3 col;
    if (masked) {
        // Real terrain is drawn here (this frame), so the LOD terrain isn't. Only under water keep the
        // lit sea floor: the real translucent water is blended over it, and the real sea floor is often
        // not drawn (sections behind the water surface get occlusion culled).
        if (!water)
            discard;
        col = Aux.rgb;
    } else {
        col = Color.rgb;
        int icon = int(Info & 0xFFFFu);
        if (icon > 0) {
            // The real block texture, applied as detail on top of the averaged color.
            float texelsPerPixel = max(length(gx), length(gy)) * 16.0;
            // Where a pixel covers many texels, the texture averages out (as with mipmaps).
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

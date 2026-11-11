#version 140
in vec3 aPos;
in vec4 aColor;
in vec4 aAux;
in uint aInfo;

uniform mat4 modelView;
uniform mat4 proj;
uniform vec3 renderOffset;
uniform vec2 fogStartEnd;
uniform int fogMode;
uniform float fogDensity;
uniform int fogEnabled;
// The game's lightmap for sky light 0-15 (block light 0), and how much sea floor shows through water.
uniform vec3 skyLight[16];
uniform float waterTransmission;

out vec4 Color;
flat out vec4 Aux;
flat out uint Info;
out float FogFactor;
out vec3 APos;
out vec3 Rel;
out float ViewDepth;

void main()
{
    vec3 rel = aPos + renderOffset;
    vec4 view = modelView * vec4(rel, 1.0);
    gl_Position = proj * view;
    ViewDepth = -view.z;
    // Unlit colors, lit by sky light level like real terrain. Water: surface + sea floor lit at its depth.
    // Ice: the light level is its floor's too, the ice itself is lit by the sky.
    int light = int((aInfo >> 20) & 15u);
    vec3 floorLit = aAux.rgb * skyLight[light];
    Aux = vec4(floorLit, 1.0);
    bool water = (aInfo & (1u << 18)) != 0u;
    bool ice = (aInfo & (1u << 24)) != 0u;
    Color = vec4(water ? aColor.rgb * skyLight[15] + waterTransmission * floorLit : aColor.rgb * skyLight[ice ? 15 : light], 1.0);
    Info = aInfo;
    APos = aPos;
    Rel = rel;

    float fogFactor = 1.0;
    if (fogEnabled != 0 && fogStartEnd.y > 0.0) {
        float c = length(rel);
        fogFactor = fogMode == 0x2601
                ? clamp((fogStartEnd.y - c) / max(fogStartEnd.y - fogStartEnd.x, 0.001), 0.0, 1.0)
                : exp(-fogDensity * c);
    }
    FogFactor = fogFactor;
}

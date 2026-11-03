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
uniform vec3 skyLight;

out vec4 Color;
flat out vec4 Aux;
flat out uint Info;
out float FogFactor;
out vec3 APos;
out float ViewDepth;

void main()
{
    vec3 rel = aPos + renderOffset;
    vec4 view = modelView * vec4(rel, 1.0);
    gl_Position = proj * view;
    ViewDepth = -view.z;
    Color = vec4(aColor.rgb * skyLight, 1.0);
    Aux = vec4(aAux.rgb * skyLight, 1.0);
    Info = aInfo;
    APos = aPos;

    float fogFactor = 1.0;
    if (fogEnabled != 0 && fogStartEnd.y > 0.0) {
        float c = length(rel);
        fogFactor = fogMode == 0x2601
                ? clamp((fogStartEnd.y - c) / max(fogStartEnd.y - fogStartEnd.x, 0.001), 0.0, 1.0)
                : exp(-fogDensity * c);
    }
    FogFactor = fogFactor;
}

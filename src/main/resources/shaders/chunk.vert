#version 140
#extension GL_ARB_explicit_attrib_location : enable
precision highp float;
precision highp int;
precision lowp sampler2D;
precision lowp samplerCube;
precision mediump int;
precision lowp sampler2D;
precision lowp samplerCube;
layout (location = ATTRIB_POS) in vec3 aPos;
layout (location = ATTRIB_TEXTURE) in vec2 aTexCoord;
layout (location = ATTRIB_BRIGHTNESS) in vec2 aBTexCoord;
layout (location = ATTRIB_COLOR) in vec4 aColor;

#ifdef SIMPLIFY_MESHES
layout (location = 4) in vec4 aMQPos; // if the first coordinate is 255, it means: disable megaquad processing for this quad
#endif

uniform mat4 modelView;
uniform mat4 proj;
//uniform mat4 projInv;
uniform vec4 viewport;
uniform vec4 fogColor;
uniform vec2 fogStartEnd;
uniform int fogMode;
uniform float fogDensity;

uniform vec3 renderOffset;

out vec2 TexCoord;
out vec2 BTexCoord;
out vec4 Color;
out vec4 MQPos;
out vec4 Viewport;
//out mat4 ProjInv;
out vec4 FogColor;
out vec2 FogStartEnd;
out float FogFactor; // -1 means: disable fog
flat out vec2 ProvokingTexCoord;

void main()
{
    vec4 untransformedPos = (vec4(aPos, 1.0) + vec4(renderOffset.x, renderOffset.y + 0.12, renderOffset.z, 0));
    gl_Position = proj * modelView * untransformedPos;
	TexCoord = aTexCoord;
	BTexCoord = aBTexCoord;
	Color = aColor;
	
#ifdef SIMPLIFY_MESHES
	MQPos = aMQPos;
#endif
	
	Viewport = viewport;
//	ProjInv = projInv;
	FogColor = fogColor;
	
	if(fogStartEnd.x >= 0.0 && fogStartEnd.y >= 0.0){
		float s = fogStartEnd.x;
		float e = fogStartEnd.y;
		float c = length(untransformedPos);

		float fogFactor = fogMode == 0x2601
						? clamp((e - c) / (e - s), 0, 1) /* GL_LINEAR */
						: exp(-fogDensity * c); /* GL_EXP */
						
		
		FogFactor = fogFactor;
	} else {
		FogFactor = -1.0;
	}
	FogStartEnd = fogStartEnd;
	
	ProvokingTexCoord = aTexCoord;
}
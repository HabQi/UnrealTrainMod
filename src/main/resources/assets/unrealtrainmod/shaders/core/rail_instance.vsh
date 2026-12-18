#version 150
#ifdef GL_ARB_shader_draw_parameters
#extension GL_ARB_shader_draw_parameters : enable
#endif

#moj_import <unrealtrainmod:rail_lighting.glsl>
#moj_import <minecraft:fog.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in vec3 Normal;

uniform sampler2D Sampler1;
uniform sampler2D Sampler2;
uniform samplerBuffer RailPoses;
uniform isamplerBuffer RailLights;
#ifdef GL_ARB_shader_draw_parameters
uniform int RailFirstMDI;
#else
uniform int RailFirst;
#endif
uniform int RailStride;
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform int FogShape;

out float vertexDistance;
out vec4 vertexColor;
out vec4 lightMapColor;
out vec4 overlayColor;
out vec2 texCoord0;

void main() {
#ifdef GL_ARB_shader_draw_parameters
    int railIndex = RailFirstMDI + gl_BaseInstanceARB + gl_InstanceID;
#else
    int railIndex = RailFirst + gl_InstanceID;
#endif
    int base = railIndex * 4;
    mat4 pose = mat4(texelFetch(RailPoses, base), texelFetch(RailPoses, base + 1),
                     texelFetch(RailPoses, base + 2), texelFetch(RailPoses, base + 3));
    railIndex += int(pose[0].w);
    pose[0].w = 0.0;
    vec4 position = pose * vec4(Position, 1.0);
    gl_Position = ProjMat * ModelViewMat * position;
    vertexDistance = fog_distance(position.xyz, FogShape);
    vec3 normal = normalize(mat3(pose) * Normal);
    vertexColor = utm_rail_light(normal, Color);
    ivec2 light = texelFetch(RailLights, railIndex * RailStride + gl_VertexID).xy;
    lightMapColor = texelFetch(Sampler2, light / 16, 0);
    overlayColor = texelFetch(Sampler1, ivec2(0, 10), 0);
    texCoord0 = UV0;
}

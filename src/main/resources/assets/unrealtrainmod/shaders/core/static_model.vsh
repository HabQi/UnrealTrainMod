#version 150

#moj_import <minecraft:light.glsl>
#moj_import <unrealtrainmod:rail_lighting.glsl>
#moj_import <minecraft:fog.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in vec3 Normal;

uniform sampler2D Sampler1;
uniform sampler2D Sampler2;
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform mat4 ModelMat;
uniform vec3 RenderOrigin;
uniform mat3 NormalMat;
uniform ivec2 LightUV;
uniform ivec2 OverlayUV;
uniform int FogShape;
uniform vec3 Light0_Direction;
uniform vec3 Light1_Direction;
uniform int DirectionalLighting;
uniform float SurfaceEmission;

out float vertexDistance;
out vec4 vertexColor;
out vec4 lightMapColor;
out vec4 overlayColor;
out vec2 texCoord0;

void main() {
    vec4 posedPosition = ModelMat * vec4(Position, 1.0);
    gl_Position = ProjMat * ModelViewMat * posedPosition;
    vertexDistance = fog_distance(posedPosition.xyz + RenderOrigin, FogShape);
    vec3 posedNormal = normalize(NormalMat * Normal);
    if (DirectionalLighting == 2) vertexColor = utm_rail_light(posedNormal, Color);
    else if (DirectionalLighting == 1) vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, posedNormal, Color);
    else vertexColor = Color;
    vertexColor = mix(vertexColor, Color, SurfaceEmission);
    lightMapColor = texelFetch(Sampler2, LightUV / 16, 0);
    lightMapColor = mix(lightMapColor, vec4(1.0), SurfaceEmission);
    overlayColor = texelFetch(Sampler1, OverlayUV, 0);
    texCoord0 = UV0;
}

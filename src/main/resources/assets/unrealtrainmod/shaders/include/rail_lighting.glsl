// World-space unit normal. Keep opposite sides equally bright as the track turns.
vec4 utm_rail_light(vec3 normal, vec4 color) {
    float shade = 0.725 + 0.275 * normal.y + 0.05 * normal.z * normal.z;
    return vec4(color.rgb * shade, color.a);
}

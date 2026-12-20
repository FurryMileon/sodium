#if defined(VULKAN) && defined(SODIUM_FACE40) && __VERSION__ < 400
#extension GL_ARB_gpu_shader5 : require
#endif

// The position of the vertex around the model origin
vec3 _vert_position;

// The block texture coordinate of the vertex
vec2 _vert_tex_diffuse_coord;
vec2 _vert_tex_diffuse_coord_bias;

// The light texture coordinate of the vertex
vec2 _vert_tex_light_coord;

// The color of the vertex
vec4 _vert_color;

// The index of the draw command which this vertex belongs to
uint _draw_id;

// The material bits for the primitive
uint _material_params;

const uint POSITION_BITS        = 20u;
const uint POSITION_MAX_COORD   = 1u << POSITION_BITS;
const uint POSITION_MAX_VALUE   = POSITION_MAX_COORD - 1u;

const uint TEXTURE_BITS         = 15u;
const uint TEXTURE_MAX_COORD    = 1u << TEXTURE_BITS;
const uint TEXTURE_MAX_VALUE    = TEXTURE_MAX_COORD - 1u;

const float VERTEX_SCALE = 32.0 / float(POSITION_MAX_COORD);
const float VERTEX_OFFSET = -8.0;

#ifndef SODIUM_FACE40
layout(location = 0) in uvec2 a_Position;
layout(location = 1) in vec4 a_Color;
layout(location = 2) in uvec2 a_TexCoord;
layout(location = 3) in uvec4 a_LightAndData;

#endif

uvec3 _deinterleave_u20x3(uvec2 data) {
    uvec3 hi = (uvec3(data.x) >> uvec3(0u, 10u, 20u)) & 0x3FFu;
    uvec3 lo = (uvec3(data.y) >> uvec3(0u, 10u, 20u)) & 0x3FFu;

    return (hi << 10u) | lo;
}

#ifdef SODIUM_FACE40
// One texel per face. The section stores exact post-AO color/light pairs separately.
// Locations are relative to the record, so arena moves require no pointer fixups.
uniform usamplerBuffer u_Face40;
uniform usamplerBuffer u_Models;

uint _cube_vertex(uint header, uvec2 bounds, int corner) {
    ivec3 p = ivec3((uvec3(header) >> uvec3(0, 5, 10)) & 31u);
    bool s = corner == 1 || corner == 2;
    bool t = corner >= 2;
    int axisS = int((header >> 15u) & 3u);
    int axisT = int((header >> 17u) & 3u);
    p[axisS] += s ? 1 - 2 * int((header >> 19u) & 1u) : 0;
    p[axisT] += t ? 1 - 2 * int((header >> 20u) & 1u) : 0;
    _vert_position = vec3(p);
    bool swapUV = (header & (1u << 21u)) != 0u;
    return (((swapUV ? t : s) ? bounds.y : bounds.x) & 0xffffu)
         | (((swapUV ? s : t) ? bounds.y : bounds.x) & 0xffff0000u);
}

void _vert_init() {
#ifdef VULKAN
    int id = gl_VertexIndex;
#else
    int id = gl_VertexID;
#endif
    int corner = id & 3;
    int first = id >> 2;
    uvec4 meta = texelFetch(u_Face40, first);
    uint ref;
    if (meta.z == 0xffffffffu) {
        ref = texelFetch(u_Face40, first + int(meta.w))[corner];
    } else {
        ref = (meta[2 + (corner >> 1)] >> ((corner & 1) * 16)) & 65535u;
    }
    uvec4 shades = texelFetch(u_Face40, first + int(ref >> 1u));
    uvec2 shade = (ref & 1u) == 0u ? shades.xy : shades.zw;
    uint header = meta.x;
    uint tag = header >> 30u;
    int aux = int(meta.y & 65535u);
    uint uv;
    if (tag == 0u) {
        // The low 16 bits already include the model base and the selected quad offset.
        uvec4 vertex = texelFetch(u_Models, int(header & 65535u) + corner);
        vec3 origin = vec3((uvec3(header) >> uvec3(16, 20, 24)) & 15u);
        if (aux != 0) origin += uintBitsToFloat(texelFetch(u_Models, aux).xyz);
        // CPU checks the range. This clamp also prevents reassociation of the
        // translation with the +8 bias (a one-grid-step error on Mesa).
        vec3 local = clamp(uintBitsToFloat(vertex.xyz) + origin, vec3(-8.0), vec3(24.0));
        // Match the two separate additions and truncation in CompactChunkVertex.
        uvec3 position = uvec3(ivec3((local - VERTEX_OFFSET) * 32768.0)) & POSITION_MAX_VALUE;
        _vert_position = vec3(position) * VERTEX_SCALE + VERTEX_OFFSET;
        uv = vertex.w;
    } else if (tag == 1u) {
        uv = _cube_vertex(header, texelFetch(u_Models, aux).xy, corner);
    } else if (tag == 2u) {
        int tail = first + int(header & 0x3fffffffu);
        uvec4 pair = texelFetch(u_Face40, tail + (corner >> 1));
        uvec2 packedPos = (corner & 1) == 0 ? pair.xy : pair.zw;
        _vert_position = (_deinterleave_u20x3(packedPos) * VERTEX_SCALE) + VERTEX_OFFSET;
        uv = texelFetch(u_Face40, tail + 2)[corner];
    } else {
        int pairs = (int((header >> 22u) & 255u) << 16) | aux;
        uvec4 b = texelFetch(u_Face40, first + (pairs >> 1));
        uv = _cube_vertex(header, (pairs & 1) == 0 ? b.xy : b.zw, corner);
    }

    uvec2 tex = uvec2(uv, uv >> 16u) & 65535u;
    _vert_tex_diffuse_coord = vec2(tex & TEXTURE_MAX_VALUE) / float(TEXTURE_MAX_COORD);
    _vert_tex_diffuse_coord_bias = mix(vec2(-1.0), vec2(1.0), bvec2(tex >> TEXTURE_BITS));
    vec4 channels = vec4((uvec4(shade.x) >> uvec4(0, 8, 16, 24)) & 255u);
#ifdef VULKAN
    // Match RGBA8_UNORM vertex fetch: undo the upward rounding of the FP32 reciprocal
    // before the final rounding, using the low part of 1/255 - float(1/255).
    precise vec4 normalized = fma(channels, vec4(1.0 / 255.0), channels * (-2.319175824e-10));
    _vert_color = normalized;
#else
    _vert_color = channels * (1.0 / 255.0);
#endif
    uint light = shade.y;
    _vert_tex_light_coord = vec2(uvec2(light, light >> 8u) & 255u) / 256.0;
    _material_params = (meta.y >> 16u) & 255u;
    _draw_id = meta.y >> 24u;
}
#else
vec2 _get_texcoord() {
    return vec2(a_TexCoord & TEXTURE_MAX_VALUE) / float(TEXTURE_MAX_COORD);
}

vec2 _get_texcoord_bias() {
    return mix(vec2(-1.0), vec2(1.0), bvec2(a_TexCoord >> TEXTURE_BITS));
}

void _vert_init() {
    _vert_position = (_deinterleave_u20x3(a_Position) * VERTEX_SCALE) + VERTEX_OFFSET;
    _vert_color = a_Color;
    _vert_tex_diffuse_coord = _get_texcoord();
    _vert_tex_diffuse_coord_bias = _get_texcoord_bias();

    _vert_tex_light_coord = vec2(a_LightAndData.xy) / vec2(256.0);

    _material_params = a_LightAndData[2];
    _draw_id = a_LightAndData[3];
}
#endif

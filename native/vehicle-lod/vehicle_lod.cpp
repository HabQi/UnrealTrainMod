/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
#include <jni.h>
#include <meshoptimizer.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <exception>
#include <vector>

namespace {
struct Vertex {
    std::array<float, 8> data;
    std::uint32_t color;
};

struct Normal {
    float x = 0, y = 0, z = 0;
    float dot(const Normal& other) const { return x * other.x + y * other.y + z * other.z; }
};

Normal faceNormal(const Vertex& a, const Vertex& b, const Vertex& c) {
    const auto& p = a.data;
    const auto& q = b.data;
    const auto& r = c.data;
    Normal u{q[0] - p[0], q[1] - p[1], q[2] - p[2]}, v{r[0] - p[0], r[1] - p[1], r[2] - p[2]};
    Normal n{u.y * v.z - u.z * v.y, u.z * v.x - u.x * v.z, u.x * v.y - u.y * v.x};
    float length = std::sqrt(n.dot(n));
    return length > 0 ? Normal{n.x / length, n.y / length, n.z / length} : Normal{};
}

std::vector<unsigned> simplify(std::vector<unsigned> indices, const std::vector<Vertex>& original, float scaleU, float scaleV) {
    std::vector<unsigned> remap(original.size());
    size_t count = meshopt_generateVertexRemap(remap.data(), indices.data(), indices.size(), original.data(), original.size(), sizeof(Vertex));
    std::vector<unsigned> reverse(count);
    for (unsigned i = 0; i < original.size(); ++i) {
        if (remap[i] < count) reverse[remap[i]] = i;
    }
    std::vector<Vertex> vertices(count);
    meshopt_remapVertexBuffer(vertices.data(), original.data(), original.size(), sizeof(Vertex), remap.data());
    for (auto& index : indices) index = remap[index];

    std::vector<unsigned> positions(count);
    meshopt_generatePositionRemap(positions.data(), vertices.front().data.data(), count, sizeof(Vertex));
    std::vector<unsigned char> locks(count);
    for (unsigned i = 0; i < count; ++i) {
        if (i != positions[i]) locks[i] = locks[positions[i]] = meshopt_SimplifyVertex_Lock;
    }
    auto planarLocks = locks;
    std::vector<Normal> firstNormal(count);
    for (size_t i = 0; i < indices.size(); i += 3) {
        auto n = faceNormal(vertices[indices[i]], vertices[indices[i + 1]], vertices[indices[i + 2]]);
        if (n.dot(n) == 0) continue;
        for (size_t corner = 0; corner < 3; ++corner) {
            unsigned v = indices[i + corner];
            auto& first = firstNormal[v];
            if (first.dot(first) == 0) first = n;
            float agreement = first.dot(n);
            if (agreement < 0.999999f) planarLocks[v] = meshopt_SimplifyVertex_Lock;
            if (agreement < 0.707107f) locks[v] = meshopt_SimplifyVertex_Lock;
        }
    }

    std::vector<std::array<float, 9>> attributes(count);
    for (size_t i = 0; i < count; ++i) {
        const auto& v = vertices[i];
        auto channel = [&](unsigned shift) { return float((v.color >> shift) & 255) / 255; };
        attributes[i] = {v.data[3] * scaleU, v.data[4] * scaleV, v.data[5], v.data[6], v.data[7],
                         channel(16), channel(8), channel(0), channel(24)};
    }
    const float weights[] = {1, 1, .5f, .5f, .5f, 1, 1, 1, 1};
    const unsigned flags = meshopt_SimplifyLockBorder | meshopt_SimplifyErrorAbsolute;
    const size_t target = std::max<size_t>(3, indices.size() / 15 * 3);
    std::vector<unsigned> output(indices.size());
    auto reduce = [&](const auto& protectedVertices, float error) {
        auto size = meshopt_simplifyWithAttributes(output.data(), indices.data(), indices.size(),
                vertices.front().data.data(), count, sizeof(Vertex), attributes.front().data(), sizeof(attributes.front()),
                weights, 9, protectedVertices.data(), target, error, flags, nullptr);
        if (size > 0 && size < indices.size()) indices.assign(output.begin(), output.begin() + size);
    };
    reduce(planarLocks, 0);
    if (indices.size() > target) reduce(locks, .10f);
    for (auto& index : indices) index = reverse[index];
    return indices;
}
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_unrealtrainmod_client_model_VehicleMeshOptimizer_simplify(JNIEnv* env, jclass, jfloatArray data,
        jintArray argb, jintArray triangles, jfloat scaleU, jfloat scaleV) {
    try {
        auto count = env->GetArrayLength(argb);
        auto references = env->GetArrayLength(triangles);
        std::vector<float> raw(env->GetArrayLength(data));
        std::vector<jint> colors(count);
        std::vector<jint> source(references);
        env->GetFloatArrayRegion(data, 0, static_cast<jsize>(raw.size()), raw.data());
        env->GetIntArrayRegion(argb, 0, count, colors.data());
        env->GetIntArrayRegion(triangles, 0, references, source.data());
        if (env->ExceptionCheck()) return nullptr;
        std::vector<Vertex> vertices(count);
        for (jsize i = 0; i < count; ++i) {
            std::copy_n(raw.data() + size_t(i) * 8, 8, vertices[i].data.data());
            vertices[i].color = static_cast<std::uint32_t>(colors[i]);
        }
        auto result = simplify(std::vector<unsigned>(source.begin(), source.end()), vertices, scaleU, scaleV);
        source.assign(result.begin(), result.end());
        auto output = env->NewIntArray(static_cast<jsize>(source.size()));
        if (output) env->SetIntArrayRegion(output, 0, static_cast<jsize>(source.size()), source.data());
        return output;
    } catch (const std::exception& exception) {
        if (auto type = env->FindClass("java/lang/IllegalStateException")) env->ThrowNew(type, exception.what());
        return nullptr;
    }
}

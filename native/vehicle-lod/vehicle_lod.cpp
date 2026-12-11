/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
#include <jni.h>
#include <meshoptimizer.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <exception>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {
struct Vertex {
    std::array<float, 8> data;
    std::uint32_t color;
};

struct RemappedMesh {
    std::vector<Vertex> vertices;
    std::vector<unsigned> indices;
    std::vector<unsigned> reverse;
    std::vector<unsigned> positions;
};

struct Normal {
    float x = 0, y = 0, z = 0;
    float dot(const Normal& other) const { return x * other.x + y * other.y + z * other.z; }
};
struct EdgeUse {
    unsigned count = 0;
    int direction = 0;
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

RemappedMesh remapMesh(std::vector<unsigned> indices, const std::vector<Vertex>& original) {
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
    return {std::move(vertices), std::move(indices), std::move(reverse), std::move(positions)};
}

std::vector<std::array<float, 9>> meshAttributes(const std::vector<Vertex>& vertices, float scaleU, float scaleV) {
    std::vector<std::array<float, 9>> attributes(vertices.size());
    for (size_t i = 0; i < vertices.size(); ++i) {
        const auto& v = vertices[i];
        auto channel = [&](unsigned shift) { return float((v.color >> shift) & 255) / 255; };
        attributes[i] = {v.data[3] * scaleU, v.data[4] * scaleV, v.data[5], v.data[6], v.data[7],
                         channel(16), channel(8), channel(0), channel(24)};
    }
    return attributes;
}

std::vector<unsigned> simplifyVehicle(RemappedMesh mesh, float scaleU, float scaleV, float errorLimit, float& error) {
    auto& vertices = mesh.vertices;
    auto& indices = mesh.indices;
    const auto& positions = mesh.positions;
    size_t count = vertices.size();
    std::vector<unsigned char> locks(count);
    std::vector<unsigned char> planarLocks(count);
    for (unsigned i = 0; i < count; ++i) {
        unsigned position = positions[i];
        if (i == position) continue;
        planarLocks[position] = meshopt_SimplifyVertex_Lock;
        const auto& a = vertices[i];
        const auto& b = vertices[position];
        Normal an{a.data[5], a.data[6], a.data[7]}, bn{b.data[5], b.data[6], b.data[7]};
        if (std::abs(a.data[3] - b.data[3]) * scaleU > 1e-5f ||
                std::abs(a.data[4] - b.data[4]) * scaleV > 1e-5f ||
                an.dot(bn) < .707107f || a.color != b.color)
            locks[position] = meshopt_SimplifyVertex_Protect;
    }
    std::vector<Normal> firstNormal(count);
    constexpr float hardFoldCosine = .5f; // 60 degrees
    constexpr float preferredFoldCosine = .70710678f; // 45 degrees
    std::unordered_map<std::uint64_t, EdgeUse> edges;
    edges.reserve(indices.size() / 2);
    for (size_t i = 0; i < indices.size(); i += 3) {
        auto n = faceNormal(vertices[indices[i]], vertices[indices[i + 1]], vertices[indices[i + 2]]);
        if (n.dot(n) == 0) continue;
        for (size_t corner = 0; corner < 3; ++corner) {
            unsigned v = indices[i + corner];
            unsigned position = positions[v];
            unsigned next = positions[indices[i + (corner + 1) % 3]];
            if (position != next) {
                std::uint64_t key = (std::uint64_t(std::min(position, next)) << 32) | std::max(position, next);
                auto& edge = edges[key];
                ++edge.count;
                edge.direction += position < next ? 1 : -1;
            }
            auto& first = firstNormal[position];
            if (first.dot(first) == 0) first = n;
            float agreement = first.dot(n);
            if (agreement < 0.999999f) planarLocks[position] = meshopt_SimplifyVertex_Lock;
            if (agreement <= hardFoldCosine) locks[position] |= meshopt_SimplifyVertex_Lock;
            else if (agreement <= preferredFoldCosine) locks[position] |= meshopt_SimplifyVertex_Priority;
        }
    }
    for (const auto& [edge, use] : edges) {
        if (use.count == 2 && use.direction == 0) continue;
        auto a = static_cast<unsigned>(edge >> 32), b = static_cast<unsigned>(edge);
        locks[a] |= meshopt_SimplifyVertex_Lock;
        locks[b] |= meshopt_SimplifyVertex_Lock;
        planarLocks[a] |= meshopt_SimplifyVertex_Lock;
        planarLocks[b] |= meshopt_SimplifyVertex_Lock;
    }
    for (unsigned i = 0; i < count; ++i) {
        auto lock = locks[positions[i]];
        if (lock & meshopt_SimplifyVertex_Lock) lock &= ~meshopt_SimplifyVertex_Priority;
        locks[i] = lock;
        planarLocks[i] = planarLocks[positions[i]];
    }

    auto attributes = meshAttributes(vertices, scaleU, scaleV);
    const float weights[] = {1, 1, .5f, .5f, .5f, 1, 1, 1, 1};
    const unsigned flags = meshopt_SimplifyLockBorder | meshopt_SimplifyErrorAbsolute;
    const size_t target = std::max<size_t>(3, indices.size() / 15 * 3);
    std::vector<unsigned> output(indices.size());
    auto reduce = [&](const auto& protectedVertices, float limit, unsigned extraFlags) {
        float measured = 0;
        auto size = meshopt_simplifyWithAttributes(output.data(), indices.data(), indices.size(),
                vertices.front().data.data(), count, sizeof(Vertex), attributes.front().data(), sizeof(attributes.front()),
                weights, 9, protectedVertices.data(), target, limit, flags | extraFlags, &measured);
        if (size > 0 && size < indices.size()) {
            indices.assign(output.begin(), output.begin() + size);
            error = measured;
        }
    };
    reduce(planarLocks, 0, 0);
    if (indices.size() > target)
        reduce(locks, errorLimit, meshopt_SimplifyPermissive | meshopt_SimplifyPreserveFolds);
    for (auto& index : indices) index = mesh.reverse[index];
    return std::move(indices);
}

void lockCurveSections(const std::vector<Vertex>& vertices, std::vector<unsigned char>& locks) {
    constexpr double spacing = 0.5;
    constexpr double tolerance = 1e-4;
    auto z = [](const Vertex& v) { return double(v.data[2]); };
    auto [first, last] = std::minmax_element(vertices.begin(), vertices.end(),
            [&](const auto& a, const auto& b) { return z(a) < z(b); });
    if (z(*last) - z(*first) <= spacing) return;

    // Retain an authored section near the center of each occupied half-block interval.
    std::unordered_map<double, double> sections;
    for (const auto& vertex : vertices) {
        double distance = z(vertex);
        double section = std::round(distance / spacing);
        auto [entry, inserted] = sections.try_emplace(section, distance);
        if (!inserted && std::abs(distance - section * spacing) < std::abs(entry->second - section * spacing))
            entry->second = distance;
    }
    for (size_t i = 0; i < vertices.size(); ++i) {
        double distance = z(vertices[i]);
        double section = sections.at(std::round(distance / spacing));
        if (std::abs(distance - section) <= tolerance) locks[i] |= meshopt_SimplifyVertex_Lock;
    }
}

std::vector<unsigned> simplifyRail(RemappedMesh mesh, double period, bool curved, const std::vector<jbyte>& vertexLocks) {
    auto& [vertices, indices, reverse, positions] = mesh;
    // Placed turnout geometry already follows the curve. Its open edges include the chunk joins.
    const bool repeated = period > 0;
    std::vector<unsigned char> locks(vertices.size());
    for (size_t i = 0; i < vertices.size(); ++i) {
        const auto& vertex = vertices[i];
        unsigned position = positions[i];
        if ((!vertexLocks.empty() && vertexLocks[reverse[i]]) ||
                (repeated && std::abs(std::remainder(double(vertex.data[2]) - period / 2, period)) <= 1e-4))
            locks[position] |= meshopt_SimplifyVertex_Lock;
        if (vertex.color != vertices[position].color)
            locks[position] |= meshopt_SimplifyVertex_Protect;
    }
    for (size_t i = 0; i < vertices.size(); ++i) locks[i] = locks[positions[i]];
    if (repeated && curved) lockCurveSections(vertices, locks);

    auto attributes = meshAttributes(vertices, 1, 1);
    constexpr float weights[] = {.12f, .12f, .03f, .03f, .03f, .08f, .08f, .08f, .12f};
    constexpr unsigned flags = meshopt_SimplifyLockBorder | meshopt_SimplifyErrorAbsolute |
            meshopt_SimplifyPermissive | meshopt_SimplifyPreserveFolds;
    const size_t target = std::max<size_t>(12, indices.size() / 3 * 2 / 5) * 3;
    std::vector<unsigned> output(indices.size());
    const size_t size = meshopt_simplifyWithAttributes(output.data(), indices.data(), indices.size(),
            vertices.front().data.data(), vertices.size(), sizeof(Vertex), attributes.front().data(), sizeof(attributes.front()),
            weights, 9, locks.data(), target, curved ? .025f : .035f, flags, nullptr);
    output.resize(size);
    for (auto& index : output) index = reverse[index];
    return output;
}

template<class Simplify>
jintArray simplifyMesh(JNIEnv* env, jfloatArray data, jintArray argb, jintArray triangles, Simplify simplify) {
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
        auto mesh = remapMesh(std::vector<unsigned>(source.begin(), source.end()), vertices);
        auto result = simplify(std::move(mesh));
        if (env->ExceptionCheck()) return nullptr;
        source.assign(result.begin(), result.end());
        auto output = env->NewIntArray(static_cast<jsize>(source.size()));
        if (output) env->SetIntArrayRegion(output, 0, static_cast<jsize>(source.size()), source.data());
        return output;
    } catch (const std::exception& exception) {
        if (auto type = env->FindClass("java/lang/IllegalStateException")) env->ThrowNew(type, exception.what());
        return nullptr;
    }
}
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_unrealtrainmod_model_MeshOptimizer_simplifyVehicle(JNIEnv* env, jclass, jfloatArray data,
        jintArray argb, jintArray triangles, jfloat scaleU, jfloat scaleV, jfloat errorLimit, jfloatArray measured) {
    return simplifyMesh(env, data, argb, triangles, [&](RemappedMesh mesh) {
        float error = 0;
        auto result = simplifyVehicle(std::move(mesh), scaleU, scaleV, errorLimit, error);
        env->SetFloatArrayRegion(measured, 0, 1, &error);
        return result;
    });
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_unrealtrainmod_model_MeshOptimizer_simplifyRail(JNIEnv* env, jclass, jfloatArray data,
        jintArray argb, jintArray triangles, jdouble period, jboolean curved, jbyteArray authoredLocks) {
    return simplifyMesh(env, data, argb, triangles, [&](RemappedMesh mesh) {
        std::vector<jbyte> locks;
        if (authoredLocks) {
            auto count = env->GetArrayLength(authoredLocks);
            if (count != env->GetArrayLength(argb)) {
                if (auto type = env->FindClass("java/lang/IllegalArgumentException")) env->ThrowNew(type, "Expected one lock per rail vertex");
                return std::vector<unsigned>{};
            }
            locks.resize(count);
            env->GetByteArrayRegion(authoredLocks, 0, count, locks.data());
            if (env->ExceptionCheck()) return std::vector<unsigned>{};
        }
        return simplifyRail(std::move(mesh), period, curved, locks);
    });
}

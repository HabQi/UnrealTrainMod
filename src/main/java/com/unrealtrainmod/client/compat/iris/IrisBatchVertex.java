/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** A private AST of Iris's already transformed vertex source. The parser is optional, just like Iris. */
final class IrisBatchVertex {
    private static final String AST = "io.github.douira.glsl_transformer.ast.";
    private final Object parser, root, unit, identifiers;
    private final Method lookup, parent, print, replace;
    private final List<String> declarations = new ArrayList<>(), assignments = new ArrayList<>();

    IrisBatchVertex(String source) throws ReflectiveOperationException {
        if (source.contains("utmRail") || source.contains("utmPoseBatch")) throw new IllegalArgumentException("reserved batch identifiers");
        var parserType = Class.forName(AST + "transform.ASTParser");
        var node = Class.forName(AST + "node.abstract_node.ASTNode");
        var rootType = Class.forName(AST + "query.Root");
        parser = parserType.getConstructor().newInstance();
        parserType.getMethod("setThrowParseErrors", boolean.class).invoke(parser, true);
        root = Class.forName(AST + "query.RootSupplier").getMethod("supplyDefault").invoke(null);
        unit = parserType.getMethod("parseTranslationUnit", rootType, String.class).invoke(parser, root, source);
        identifiers = rootType.getField("identifierIndex").get(root);
        lookup = identifiers.getClass().getMethod("get", String.class);
        parent = node.getMethod("getParent");
        print = Class.forName(AST + "print.ASTPrinter").getMethod("printSimple", node);
        replace = rootType.getMethod("replaceReferenceExpressions", parserType, String.class, String.class);
    }

    private Set<?> occurrences(String name) throws ReflectiveOperationException {
        return (Set<?>)lookup.invoke(identifiers, name);
    }

    private boolean input(String name, String type, String variable, String expression) throws ReflectiveOperationException {
        return replaceInput("in", name, type, variable, expression);
    }

    private boolean replaceInput(String qualifier, String name, String type, String variable, String expression)
            throws ReflectiveOperationException {
        boolean declared = false, read = false;
        for (var id : occurrences(name)) {
            var use = parent.invoke(id);
            switch (use.getClass().getSimpleName()) {
                case "DeclarationMember" -> {
                    var declaration = parent.invoke(use);
                    var external = parent.invoke(declaration);
                    // Reject shadowing, arrays, initializers and ambiguous/multiple declarators.
                    String text = ((String)print.invoke(null, declaration)).replaceAll("\\s+", " ").trim();
                    if (declared || parent.invoke(external) != unit
                            || !text.matches("(?:layout *\\([^)]*\\) *)?" + qualifier + " " + type + " " + name + " *;?")) {
                        throw new IllegalArgumentException("ambiguous input " + name);
                    }
                    declared = true;
                }
                case "ReferenceExpression" -> {
                    var function = use;
                    while (function != null && !function.getClass().getSimpleName().equals("FunctionDefinition")) {
                        function = parent.invoke(function);
                    }
                    if (function == null) throw new IllegalArgumentException("global initializer " + name);
                    read = true;
                }
                default -> throw new IllegalArgumentException("unsupported use of " + name);
            }
        }
        if (!read) return false;
        if (!declared) throw new IllegalArgumentException("missing input " + name);
        replace.invoke(root, parser, name, variable);
        declarations.add(type + " " + variable + ";");
        assignments.add(variable + " = " + expression + ";");
        return true;
    }

    String transformRail(boolean baseInstance) throws ReflectiveOperationException {
        for (var name : List.of("gl_VertexID", "gl_InstanceID", "gl_BaseInstance", "gl_DrawID", "iris_vertex_offset")) {
            if (!occurrences(name).isEmpty()) throw new IllegalArgumentException("unsupported input " + name);
        }
        String pose = "utmRailPose";
        if (baseInstance && (!occurrences("gl_BaseInstanceARB").isEmpty() || !occurrences("gl_DrawIDARB").isEmpty()))
            throw new IllegalArgumentException("pack consumes draw parameters");
        declarations.add("uniform samplerBuffer utmRailPoses;");
        declarations.add("uniform int utmRailFirst;");
        declarations.add("int utmRailIndex;");
        declarations.add("mat4 utmRailPose;");
        assignments.add("utmRailIndex = utmRailFirst + gl_InstanceID" + (baseInstance ? " + gl_BaseInstanceARB" : "") + ";");
        assignments.add("utmRailPose = mat4(texelFetch(utmRailPoses, utmRailIndex * 4), "
                + "texelFetch(utmRailPoses, utmRailIndex * 4 + 1), texelFetch(utmRailPoses, utmRailIndex * 4 + 2), "
                + "texelFetch(utmRailPoses, utmRailIndex * 4 + 3));");
        // The compacted pose keeps its original per-vertex light row. Direct pages carry zero.
        assignments.add("utmRailIndex += int(utmRailPose[0].w);");
        assignments.add("utmRailPose[0].w = 0.0;");
        if (!input("iris_Position", "vec3", "utmRailPosition", "(" + pose + " * vec4(iris_Position, 1.0)).xyz")) {
            throw new IllegalArgumentException("missing position");
        }
        // Native rail poses have a positive uniform scale and an orthonormal frame.
        input("iris_Normal", "vec3", "utmRailNormal", "normalize(mat3(" + pose + ") * iris_Normal)");
        input("at_tangent", "vec4", "utmRailTangent",
                "vec4(normalize(mat3(" + pose + ") * at_tangent.xyz), at_tangent.w)");
        if (input("iris_UV2", "ivec2", "utmRailLight",
                "texelFetch(utmRailLights, utmRailIndex * utmRailStride + gl_VertexID).xy")) {
            declarations.add("uniform isamplerBuffer utmRailLights;");
            declarations.add("uniform int utmRailStride;");
        }
        return baseInstance ? drawParameters(inject().stripLeading()) : inject();
    }

    String transformVehicle(boolean instances) throws ReflectiveOperationException {
        for (var name : List.of("gl_DrawID", "gl_DrawIDARB", "iris_vertex_offset")) {
            if (!occurrences(name).isEmpty()) throw new IllegalArgumentException("unsupported input " + name);
        }
        if (instances) for (var name : List.of("gl_InstanceID", "gl_InstanceIDARB", "gl_BaseInstance", "gl_BaseInstanceARB")) {
            if (!occurrences(name).isEmpty()) throw new IllegalArgumentException("unsupported input " + name);
        }
        String index = instances ? "[gl_InstanceID]" : "[gl_DrawIDARB]";
        // Keep the pack's local coordinates intact. Substitute only the per-draw Iris uniforms.
        String length = "[" + IrisVehicleBatch.LIMIT + "];";
        declarations.add("uniform mat4 utmPoseBatchViews" + length);
        if (!replaceInput("uniform", "iris_ModelViewMat", "mat4", "utmPoseBatchView", "utmPoseBatchViews" + index)) {
            throw new IllegalArgumentException("missing model view");
        }
        boolean inverse = replaceInput("uniform", "iris_ModelViewMatInverse", "mat4", "utmPoseBatchInverse",
                "utmPoseBatchInverses" + index);
        boolean normal = replaceInput("uniform", "iris_NormalMat", "mat3", "utmPoseBatchNormal",
                "transpose(mat3(utmPoseBatchInverses" + index + "))");
        if (inverse || normal) declarations.add("uniform mat4 utmPoseBatchInverses" + length);
        if (input("iris_UV2", "ivec2", "utmPoseBatchLight", "utmPoseBatchLights" + index)) {
            declarations.add("uniform ivec2 utmPoseBatchLights" + length);
        }
        String source = inject().stripLeading();
        return instances ? source : drawParameters(source);
    }

    private static String drawParameters(String source) {
        int line = source.indexOf('\n') + 1;
        if (line == 0 || !source.startsWith("#version")) throw new IllegalArgumentException("missing GLSL version");
        return source.substring(0, line) + "#extension GL_ARB_shader_draw_parameters : require\n" + source.substring(line);
    }

    private String inject() throws ReflectiveOperationException {
        var point = Class.forName(AST + "transform.ASTInjectionPoint");
        unit.getClass().getMethod("parseAndInjectNodes", parser.getClass(), point, String[].class)
                .invoke(unit, parser, point.getField("BEFORE_DECLARATIONS").get(null), declarations.toArray(String[]::new));
        unit.getClass().getMethod("prependMainFunctionBody", parser.getClass(), String[].class)
                .invoke(unit, parser, assignments.toArray(String[]::new));
        return (String)print.invoke(null, unit);
    }
}

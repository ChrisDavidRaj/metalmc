package com.metalmc.integration.opengl.glsl;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java reflection metadata produced by {@link GlslToMslTranslator} for a linked
 * OpenGL shader program compiled to Metal Shading Language (MSL 2.4).
 */
public final class GlslReflection {

    public enum BindingKind {
        TEX_2D(0),
        TEX_2D_ARRAY(1),
        TEX_3D(2),
        TEX_CUBE(3),
        TEX_BUFFER(4),
        SSBO(5),
        TEX_2D_SHADOW(0);

        public final int metalTexType;

        BindingKind(int metalTexType) {
            this.metalTexType = metalTexType;
        }

        public boolean isTextureUnit() {
            return this != TEX_BUFFER && this != SSBO;
        }

        public boolean isBufferSlot() {
            return this == TEX_BUFFER || this == SSBO;
        }
    }

    public enum SamplerKind {
        FLOAT,
        INT,
        UINT
    }

    public record UniformInfo(
        String name,
        String glslType,
        int glType,
        int offset,
        int arraySize,
        int elementStride,
        int componentCount,
        int rows,
        int cols,
        boolean isSampler,
        boolean isBufferTexture,
        int bindingSlot,
        int location
    ) {
        public boolean isMatrix() {
            return rows > 1 && cols > 1;
        }
    }

    public record AttribInfo(
        String name,
        String glslType,
        int glType,
        int location,
        int arraySize,
        boolean isInteger
    ) {}

    public record VaryingInfo(
        String name,
        String glslType,
        int componentCount,
        boolean isInteger,
        boolean isUnsigned,
        boolean isFlat,
        int arraySize
    ) {}

    public record TextureBindingInfo(
        String name,
        BindingKind kind,
        SamplerKind samplerKind,
        int slot,
        int uniformLocation
    ) {}

    public record ProgramLayout(
        String mslSource,
        boolean hasFragment,
        boolean hasCompute,
        int uniformBufferSize,
        int tboCompsOffset,
        int tfStrideBytes,
        int tfBufferMode,
        int[] tfBufferStrides,
        int localSizeX,
        int localSizeY,
        int localSizeZ,
        Map<String, UniformInfo> uniformsByName,
        Map<Integer, UniformInfo> uniformsByLocation,
        List<AttribInfo> attributes,
        Map<String, Integer> attribLocations,
        List<TextureBindingInfo> textureBindings,
        List<TextureBindingInfo> bufferBindings,
        List<VaryingInfo> tfVaryings,
        Map<String, Integer> uniformBlockBindings,
        String errorMessage
    ) {
        public static final int MAX_TF_BUFFERS = 4;

        public boolean isValid() {
            return mslSource != null && !mslSource.isEmpty() && (errorMessage == null || errorMessage.isEmpty());
        }

        public boolean isTfSeparateAttribs() {
            return tfBufferMode == 0x8C8D; // GL_SEPARATE_ATTRIBS
        }

        public int tfBufferCount() {
            if (tfVaryings == null || tfVaryings.isEmpty()) return 0;
            if (!isTfSeparateAttribs()) return 1;
            if (tfBufferStrides != null && tfBufferStrides.length > 0) {
                return Math.min(MAX_TF_BUFFERS, tfBufferStrides.length);
            }
            return Math.min(MAX_TF_BUFFERS, tfVaryings.size());
        }

        public static ProgramLayout error(String message) {
            return new ProgramLayout(
                "",
                false,
                false,
                0,
                -1,
                0,
                0x8C8C,
                new int[0],
                1, 1, 1,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap(),
                message == null ? "Unknown GLSL translation error" : message
            );
        }

        public UniformInfo findUniform(String rawName) {
            if (rawName == null || rawName.isEmpty()) {
                return null;
            }
            UniformInfo direct = uniformsByName.get(rawName);
            if (direct != null) {
                return direct;
            }
            // Support querying "foo[0]" for array "foo" or "foo" for "foo[0]"
            if (rawName.endsWith("[0]")) {
                return uniformsByName.get(rawName.substring(0, rawName.length() - 3));
            }
            int bracket = rawName.indexOf('[');
            if (bracket > 0) {
                String base = rawName.substring(0, bracket);
                UniformInfo baseInfo = uniformsByName.get(base);
                if (baseInfo != null) {
                    return baseInfo;
                }
            }
            return null;
        }

        public int findUniformLocation(String rawName) {
            if (rawName == null || rawName.isEmpty()) {
                return -1;
            }
            UniformInfo direct = uniformsByName.get(rawName);
            if (direct != null) {
                return direct.location();
            }
            if (rawName.endsWith("[0]")) {
                UniformInfo base = uniformsByName.get(rawName.substring(0, rawName.length() - 3));
                return base == null ? -1 : base.location();
            }
            int bracket = rawName.indexOf('[');
            int close = rawName.indexOf(']', bracket + 1);
            if (bracket > 0 && close > bracket) {
                String baseName = rawName.substring(0, bracket);
                UniformInfo base = uniformsByName.get(baseName);
                if (base != null && base.arraySize() > 1) {
                    try {
                        int idx = Integer.parseInt(rawName.substring(bracket + 1, close).trim());
                        if (idx >= 0 && idx < base.arraySize()) {
                            return base.location() + idx;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            return -1;
        }

        public Map<String, UniformInfo> allUniforms() {
            return uniformsByName == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(uniformsByName));
        }
    }

    private GlslReflection() {}

    public static int glTypeForGlsl(String glslType) {
        return switch (glslType) {
            case "float" -> 0x1406;             // GL_FLOAT
            case "vec2" -> 0x8B50;              // GL_FLOAT_VEC2
            case "vec3" -> 0x8B51;              // GL_FLOAT_VEC3
            case "vec4" -> 0x8B52;              // GL_FLOAT_VEC4
            case "int" -> 0x1404;               // GL_INT
            case "ivec2" -> 0x8B53;             // GL_INT_VEC2
            case "ivec3" -> 0x8B54;             // GL_INT_VEC3
            case "ivec4" -> 0x8B55;             // GL_INT_VEC4
            case "bool" -> 0x8B56;              // GL_BOOL
            case "bvec2" -> 0x8B57;             // GL_BOOL_VEC2
            case "bvec3" -> 0x8B58;             // GL_BOOL_VEC3
            case "bvec4" -> 0x8B59;             // GL_BOOL_VEC4
            case "uint" -> 0x1405;              // GL_UNSIGNED_INT
            case "uvec2" -> 0x8DC6;             // GL_UNSIGNED_INT_VEC2
            case "uvec3" -> 0x8DC7;             // GL_UNSIGNED_INT_VEC3
            case "uvec4" -> 0x8DC8;             // GL_UNSIGNED_INT_VEC4
            case "mat2", "mat2x2" -> 0x8B5A;    // GL_FLOAT_MAT2
            case "mat3", "mat3x3" -> 0x8B5B;    // GL_FLOAT_MAT3
            case "mat4", "mat4x4" -> 0x8B5C;    // GL_FLOAT_MAT4
            case "sampler2D" -> 0x8B5E;         // GL_SAMPLER_2D
            case "sampler3D" -> 0x8B5F;         // GL_SAMPLER_3D
            case "samplerCube" -> 0x8B60;       // GL_SAMPLER_CUBE
            case "sampler2DShadow" -> 0x8B62;   // GL_SAMPLER_2D_SHADOW
            case "sampler2DArray" -> 0x8DC1;    // GL_SAMPLER_2D_ARRAY
            case "samplerBuffer" -> 0x8DC2;     // GL_SAMPLER_BUFFER
            case "isampler2D" -> 0x8DCA;        // GL_INT_SAMPLER_2D
            case "isampler3D" -> 0x8DCB;        // GL_INT_SAMPLER_3D
            case "isampler2DArray" -> 0x8DCF;   // GL_INT_SAMPLER_2D_ARRAY
            case "isamplerBuffer" -> 0x8DD0;    // GL_INT_SAMPLER_BUFFER
            case "usampler2D" -> 0x8DD2;        // GL_UNSIGNED_INT_SAMPLER_2D
            case "usampler3D" -> 0x8DD3;        // GL_UNSIGNED_INT_SAMPLER_3D
            case "usampler2DArray" -> 0x8DD7;   // GL_UNSIGNED_INT_SAMPLER_2D_ARRAY
            case "usamplerBuffer" -> 0x8DD8;    // GL_UNSIGNED_INT_SAMPLER_BUFFER
            default -> 0x1406;
        };
    }

    public static int alignUp(int value, int alignment) {
        if (alignment <= 1) return value;
        int rem = value % alignment;
        return rem == 0 ? value : value + (alignment - rem);
    }

    public static int scalarComponentCount(String glslType) {
        return switch (glslType) {
            case "float", "int", "uint", "bool", "double" -> 1;
            case "vec2", "ivec2", "uvec2", "bvec2", "dvec2" -> 2;
            case "vec3", "ivec3", "uvec3", "bvec3", "dvec3" -> 3;
            case "vec4", "ivec4", "uvec4", "bvec4", "dvec4", "mat2", "mat2x2" -> 4;
            case "mat3", "mat3x3" -> 9;
            case "mat4", "mat4x4" -> 16;
            default -> 4;
        };
    }

    public static int matrixRows(String glslType) {
        return switch (glslType) {
            case "mat2", "mat2x2" -> 2;
            case "mat3", "mat3x3" -> 3;
            case "mat4", "mat4x4" -> 4;
            default -> 1;
        };
    }

    public static int matrixCols(String glslType) {
        return matrixRows(glslType);
    }

    public static boolean isIntegerType(String glslType) {
        return glslType.equals("int") || glslType.startsWith("ivec")
            || glslType.equals("uint") || glslType.startsWith("uvec")
            || glslType.equals("bool") || glslType.startsWith("bvec");
    }

    public static boolean isUnsignedType(String glslType) {
        return glslType.equals("uint") || glslType.startsWith("uvec");
    }

    public static boolean isSamplerType(String glslType) {
        return glslType.startsWith("sampler") || glslType.startsWith("isampler") || glslType.startsWith("usampler");
    }

    public static boolean isBufferSamplerType(String glslType) {
        return glslType.equals("samplerBuffer") || glslType.equals("isamplerBuffer") || glslType.equals("usamplerBuffer");
    }

    /**
     * Byte size and alignment in Metal structs (matches MSL 2.4 layout rules).
     * Note: Metal float3 has size 16 and alignment 16 (identical to float4 in memory).
     */
    public static int[] metalSizeAlign(String glslType) {
        return switch (glslType) {
            case "float", "int", "uint", "bool", "double" -> new int[]{4, 4};
            case "vec2", "ivec2", "uvec2", "bvec2", "dvec2" -> new int[]{8, 8};
            case "vec3", "ivec3", "uvec3", "bvec3", "dvec3",
                 "vec4", "ivec4", "uvec4", "bvec4", "dvec4" -> new int[]{16, 16};
            case "mat2", "mat2x2" -> new int[]{16, 8};
            case "mat3", "mat3x3" -> new int[]{48, 16};
            case "mat4", "mat4x4" -> new int[]{64, 16};
            default -> new int[]{16, 16};
        };
    }
}

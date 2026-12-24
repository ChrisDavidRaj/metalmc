package com.metalmc.integration.opengl;

import com.metalmc.integration.opengl.GlProgramRuntime.ActiveUniform;
import com.metalmc.integration.opengl.GlProgramRuntime.ActiveVariable;
import com.metalmc.integration.opengl.GlProgramRuntime.ApiException;
import com.metalmc.integration.opengl.GlProgramRuntime.FragmentOutput;
import com.metalmc.integration.opengl.GlProgramRuntime.NamedBlock;

import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;

/**
 * ARB_program_interface_query implementation backed by {@link GlProgramRuntime}.
 */
final class GlResources {
    private static final int GL_UNIFORM = 37601;
    private static final int GL_UNIFORM_BLOCK = 37602;
    private static final int GL_PROGRAM_INPUT = 37603;
    private static final int GL_PROGRAM_OUTPUT = 37604;
    private static final int GL_SHADER_STORAGE_BLOCK = 37606;

    private static final int GL_ACTIVE_RESOURCES = 37621;
    private static final int GL_MAX_NAME_LENGTH = 37622;
    private static final int GL_MAX_NUM_ACTIVE_VARIABLES = 37623;

    private static final int GL_NAME_LENGTH = 37625;
    private static final int GL_TYPE = 37626;
    private static final int GL_ARRAY_SIZE = 37627;
    private static final int GL_OFFSET = 37628;
    private static final int GL_BLOCK_INDEX = 37629;
    private static final int GL_ARRAY_STRIDE = 37630;
    private static final int GL_MATRIX_STRIDE = 37631;
    private static final int GL_IS_ROW_MAJOR = 37632;
    private static final int GL_BUFFER_BINDING = 37634;
    private static final int GL_BUFFER_DATA_SIZE = 37635;
    private static final int GL_NUM_ACTIVE_VARIABLES = 37636;
    private static final int GL_ACTIVE_VARIABLES = 37637;
    private static final int GL_REFERENCED_BY_VERTEX_SHADER = 37638;
    private static final int GL_REFERENCED_BY_FRAGMENT_SHADER = 37642;
    private static final int GL_REFERENCED_BY_COMPUTE_SHADER = 37643;
    private static final int GL_LOCATION = 37646;
    private static final int GL_LOCATION_INDEX = 37647;

    private static final int GL_IMAGE_2D = 36941;

    private GlResources() {
    }

    private static void report(ApiException ex) {
        GlDispatchSupport.recordError(ex.errorCode());
    }

    private static ApiException invalid() {
        return new ApiException(GlDispatchSupport.GL_INVALID_ENUM, "unsupported interface or property");
    }

    private static int count(int program, int programInterface) {
        if (!GlProgramRuntime.isLinked(program)) {
            throw new ApiException(GlDispatchSupport.GL_INVALID_OPERATION, "program unlinked");
        }
        return switch (programInterface) {
            case GL_PROGRAM_INPUT -> GlProgramRuntime.activeAttribs(program).size();
            case GL_PROGRAM_OUTPUT -> GlProgramRuntime.activeOutputs(program).size();
            case GL_UNIFORM -> GlProgramRuntime.isComputeProgram(program)
                ? GlProgramRuntime.activeUniforms(program).size() + GlProgramRuntime.computeImages(program).size()
                : GlProgramRuntime.activeUniforms(program).size();
            case GL_UNIFORM_BLOCK -> GlProgramRuntime.activeUniformBlocks(program).size();
            case GL_SHADER_STORAGE_BLOCK -> GlProgramRuntime.isComputeProgram(program)
                ? GlProgramRuntime.activeStorageBlocks(program).size()
                : 0;
            default -> throw invalid();
        };
    }

    static int query(int program, int programInterface, int pname) {
        try {
            int resourceCount = count(program, programInterface);
            if (pname == GL_ACTIVE_RESOURCES) {
                return resourceCount;
            }
            if (pname != GL_MAX_NAME_LENGTH
                && (pname != GL_MAX_NUM_ACTIVE_VARIABLES || programInterface != GL_UNIFORM_BLOCK)) {
                throw invalid();
            }
            int max = 0;
            for (int i = 0; i < resourceCount; i++) {
                int candidate = pname == GL_MAX_NAME_LENGTH
                    ? utf8Length(resource(program, programInterface, i))
                    : GlProgramRuntime.activeUniformBlocks(program).get(i).activeVariables().length;
                max = Math.max(max, candidate);
            }
            return max;
        } catch (ApiException ex) {
            report(ex);
            return 0;
        }
    }

    static String name(int program, int programInterface, int index) {
        return name(program, programInterface, index, Integer.MAX_VALUE);
    }

    static String name(int program, int programInterface, int index, int bufSize) {
        try {
            if (bufSize < 0) {
                throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "negative buffer size");
            }
            String resourceName = resource(program, programInterface, index);
            return GlProgramRuntime.truncateUtf8(resourceName, bufSize);
        } catch (ApiException ex) {
            report(ex);
            return "";
        }
    }

    static void properties(int program, int programInterface, int index, int[] props, int[] length, int[] params) {
        properties(
            program,
            programInterface,
            index,
            props == null ? null : IntBuffer.wrap(props),
            length == null ? null : IntBuffer.wrap(length),
            params == null ? null : IntBuffer.wrap(params)
        );
    }

    static void properties(
        int program,
        int programInterface,
        int index,
        IntBuffer props,
        IntBuffer length,
        IntBuffer params
    ) {
        try {
            if (props == null || !props.hasRemaining()
                || params == null || params.isReadOnly()
                || (length != null && (!length.hasRemaining() || length.isReadOnly()))) {
                throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "invalid query buffers");
            }
            String resourceName = resource(program, programInterface, index);
            IntBuffer out = IntBuffer.allocate(params.remaining());
            for (int i = props.position(); i < props.limit(); i++) {
                int prop = props.get(i);
                if (prop == GL_ACTIVE_VARIABLES && programInterface == GL_UNIFORM_BLOCK) {
                    int[] vars = GlProgramRuntime.activeUniformBlocks(program).get(index).activeVariables();
                    for (int varIdx : vars) {
                        if (out.hasRemaining()) {
                            out.put(varIdx);
                        }
                    }
                } else {
                    int value = property(program, programInterface, index, resourceName, prop);
                    if (out.hasRemaining()) {
                        out.put(value);
                    }
                }
            }
            int written = out.position();
            params.duplicate().put(out.flip());
            if (length != null) {
                length.put(length.position(), written);
            }
        } catch (ApiException ex) {
            report(ex);
        }
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length + 1;
    }

    private static int computeImageIndex(int program, int index) {
        if (!GlProgramRuntime.isComputeProgram(program)) {
            return -1;
        }
        int uniformCount = GlProgramRuntime.activeUniforms(program).size();
        return index < uniformCount ? -1 : index - uniformCount;
    }

    private static String resource(int program, int programInterface, int index) {
        if (index < 0 || index >= count(program, programInterface)) {
            throw new ApiException(GlDispatchSupport.GL_INVALID_VALUE, "resource index");
        }
        return switch (programInterface) {
            case GL_PROGRAM_INPUT -> GlProgramRuntime.activeAttribs(program).get(index).name();
            case GL_PROGRAM_OUTPUT -> GlProgramRuntime.activeOutputs(program).get(index).name();
            case GL_UNIFORM -> {
                int imgIdx = computeImageIndex(program, index);
                yield imgIdx < 0
                    ? GlProgramRuntime.activeUniforms(program).get(index).name()
                    : GlProgramRuntime.computeImages(program).get(imgIdx).name();
            }
            case GL_UNIFORM_BLOCK -> GlProgramRuntime.activeUniformBlocks(program).get(index).name();
            case GL_SHADER_STORAGE_BLOCK -> GlProgramRuntime.activeStorageBlocks(program).get(index).name();
            default -> throw invalid();
        };
    }

    private static int property(int program, int programInterface, int index, String resourceName, int prop) {
        if (prop == GL_NAME_LENGTH) {
            return utf8Length(resourceName);
        }
        if (prop == GL_REFERENCED_BY_COMPUTE_SHADER) {
            return GlProgramRuntime.isComputeProgram(program) ? 1 : 0;
        }
        if (programInterface == GL_SHADER_STORAGE_BLOCK && prop == GL_BUFFER_BINDING) {
            return GlProgramRuntime.activeStorageBlocks(program).get(index).binding();
        }
        if (programInterface == GL_UNIFORM_BLOCK) {
            NamedBlock block = GlProgramRuntime.activeUniformBlocks(program).get(index);
            return switch (prop) {
                case GL_BUFFER_BINDING -> block.binding();
                case GL_BUFFER_DATA_SIZE -> block.dataSize();
                case GL_NUM_ACTIVE_VARIABLES -> block.activeVariables().length;
                case GL_REFERENCED_BY_VERTEX_SHADER, GL_REFERENCED_BY_FRAGMENT_SHADER -> 1;
                default -> throw invalid();
            };
        }
        if (programInterface == GL_PROGRAM_INPUT) {
            ActiveVariable attrib = GlProgramRuntime.activeAttribs(program).get(index);
            return switch (prop) {
                case GL_TYPE -> attrib.type();
                case GL_ARRAY_SIZE -> attrib.size();
                case GL_LOCATION -> GlProgramRuntime.getAttribLocation(program, resourceName);
                default -> throw invalid();
            };
        }
        if (programInterface == GL_PROGRAM_OUTPUT) {
            FragmentOutput output = GlProgramRuntime.activeOutputs(program).get(index);
            return switch (prop) {
                case GL_LOCATION -> output.location();
                case GL_LOCATION_INDEX -> output.index();
                case GL_ARRAY_SIZE -> output.count();
                case GL_TYPE -> output.components() == 1
                    ? new int[]{5126, 5124, 5125}[output.numericType()]
                    : new int[]{35664, 35667, 36294}[output.numericType()] + output.components() - 2;
                default -> throw invalid();
            };
        }
        if (programInterface == GL_UNIFORM) {
            if (computeImageIndex(program, index) >= 0) {
                return switch (prop) {
                    case GL_TYPE -> GL_IMAGE_2D;
                    case GL_ARRAY_SIZE -> 1;
                    case GL_BLOCK_INDEX, GL_LOCATION -> -1;
                    default -> throw invalid();
                };
            }
            ActiveUniform uniform = GlProgramRuntime.activeUniforms(program).get(index);
            return switch (prop) {
                case GL_TYPE -> uniform.type();
                case GL_ARRAY_SIZE -> uniform.size();
                case GL_LOCATION -> uniform.blockIndex() < 0
                    ? GlProgramRuntime.getUniformLocation(program, resourceName)
                    : -1;
                case GL_BLOCK_INDEX -> uniform.blockIndex();
                case GL_OFFSET -> uniform.offset();
                case GL_ARRAY_STRIDE -> uniform.arrayStride();
                case GL_MATRIX_STRIDE -> uniform.matrixStride();
                case GL_IS_ROW_MAJOR -> uniform.rowMajor() ? 1 : 0;
                case GL_REFERENCED_BY_VERTEX_SHADER -> (uniform.stages() & 1) != 0 ? 1 : 0;
                case GL_REFERENCED_BY_FRAGMENT_SHADER -> (uniform.stages() & 16) != 0 ? 1 : 0;
                default -> throw invalid();
            };
        }
        throw invalid();
    }
}

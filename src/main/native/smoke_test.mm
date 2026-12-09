#include <cstdint>
#include <fstream>
#include <iostream>
#include <sstream>
#include <vector>

extern "C" {
long metalmc_init(long cocoaWindowPtr, int width, int height, const char *shaderSrcUtf8);
void metalmc_shutdown(long ptr);
void metalmc_begin_frame(long ptr, float r, float g, float b, float a);
void metalmc_end_frame(long ptr);
int metalmc_register_vertex_format(long ptr, int stride, int posOff, int colorOff, int uv0Off, int uv1Off, int uv2Off, int normalOff);
void metalmc_draw_immediate(long ptr, const void *vData, int vBytes, const void *iData, int iBytes, int indexCount, int indexType, int primitiveMode, int shaderKind, int vertexFormatId);
int metalmc_create_fbo(long ptr, int w, int h, bool useDepth);
void metalmc_bind_fbo(long ptr, int fboId);
void metalmc_clear_fbo(long ptr, int fboId, float r, float g, float b, float a, float depth, int mask);
bool metalmc_read_fbo_rgba(long ptr, int fboId, uint8_t *outRgba, int maxBytes);
}

int main() {
    std::ifstream f("src/main/resources/metalmc/shaders/metalmc_shaders.metal");
    if (!f) {
        std::cerr << "Failed to open metalmc_shaders.metal\n";
        return 1;
    }
    std::stringstream ss;
    ss << f.rdbuf();
    std::string src = ss.str();

    long ctx = metalmc_init(0, 64, 64, src.c_str());
    if (!ctx) {
        std::cerr << "metalmc_init failed\n";
        return 2;
    }

    int fmt = metalmc_register_vertex_format(ctx, 24, 0, 12, 16, -1, -1, -1);
    int fbo1 = metalmc_create_fbo(ctx, 64, 64, true);
    int fbo2 = metalmc_create_fbo(ctx, 64, 64, true);
    if (fbo1 <= 0 || fbo2 <= 0) {
        std::cerr << "FBO creation failed\n";
        return 3;
    }

    struct V { float x, y, z; uint32_t c; float u, v; };
    V quad[4] = {
        {-1.0f, -1.0f, 0.0f, 0xFF00FF00, 0.0f, 0.0f}, // Green RGBA = (0, 255, 0, 255)
        { 1.0f, -1.0f, 0.0f, 0xFF00FF00, 1.0f, 0.0f},
        { 1.0f,  1.0f, 0.0f, 0xFF00FF00, 1.0f, 1.0f},
        {-1.0f,  1.0f, 0.0f, 0xFF00FF00, 0.0f, 1.0f},
    };
    uint16_t idx[6] = {0, 1, 2, 2, 3, 0};

    metalmc_begin_frame(ctx, 0.0f, 0.0f, 0.0f, 1.0f);
    metalmc_bind_fbo(ctx, fbo1);
    metalmc_clear_fbo(ctx, fbo1, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0x4100);
    // Draw green fullscreen quad (shaderKind=1: position_color)
    metalmc_draw_immediate(ctx, quad, sizeof(quad), idx, sizeof(idx), 6, 2, 7, 1, fmt);
    // Depth-only clear must NOT wipe green color!
    metalmc_clear_fbo(ctx, fbo1, 0.9f, 0.1f, 0.1f, 1.0f, 1.0f, 0x0100);
    metalmc_bind_fbo(ctx, fbo2);
    metalmc_clear_fbo(ctx, fbo2, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f, 0x4100);
    metalmc_draw_immediate(ctx, quad, sizeof(quad), idx, sizeof(idx), 6, 2, 7, 1, fmt);
    metalmc_end_frame(ctx);

    std::vector<uint8_t> rgba(64 * 64 * 4, 0);
    if (!metalmc_read_fbo_rgba(ctx, fbo1, rgba.data(), static_cast<int>(rgba.size()))) {
        std::cerr << "metalmc_read_fbo_rgba failed\n";
        return 4;
    }
    int r = rgba[0], g = rgba[1], b = rgba[2], a = rgba[3];
    if (r > 10 || g < 245 || b > 10 || a < 245) {
        std::cerr << "Unexpected center pixel in fbo1: (" << r << "," << g << "," << b << "," << a << ")\n";
        return 5;
    }

    metalmc_shutdown(ctx);
    std::cout << "MetalMC smoke test PASSED! (pixel=" << r << "," << g << "," << b << "," << a << ")\n";
    return 0;
}

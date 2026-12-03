#ifndef LLE64_RIPPLE_GLES_OVERLAY_H
#define LLE64_RIPPLE_GLES_OVERLAY_H

#include "ripple_gles_pipeline.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef enum LleRippleNormalCompositeMode {
    /* Calls the untouched Samsung-exact normal pipeline. */
    LLE_RIPPLE_NORMAL_COMPOSITE_SAMSUNG_EXACT = 0,
    /* Writes a local premultiplied layer for Android/SurfaceFlinger. */
    LLE_RIPPLE_NORMAL_COMPOSITE_TRANSPARENT_DELTA = 1
} LleRippleNormalCompositeMode;

typedef struct LleRippleOverlayOptions {
    float mask_low;
    float mask_high;
    float opacity;
} LleRippleOverlayOptions;

typedef struct LleRippleOverlayLocations {
    GLint position;
    GLint heights;
    GLint mesh_width;
    GLint mesh_height;
    GLint detail_width;
    GLint detail_height;
    GLint refraction;
    GLint mvp;
    GLint alpha_ratio;
    GLint fresnel;
    GLint specular;
    GLint exponent;
    GLint viewport_height;
    GLint mask_low;
    GLint mask_high;
    GLint opacity;
    GLint background;
    GLint water;
    GLint ink_scale;
    GLint ink_color;
    GLint ink_intensity;
    GLint density;
} LleRippleOverlayLocations;

typedef struct LleRippleOverlay {
    GLuint normal_program;
    GLuint ink_program;
    LleRippleOverlayLocations normal_locations;
    LleRippleOverlayLocations ink_locations;
    GLuint static_position_vbo;
    GLuint static_index_ibo;
    GLsizei static_vertex_float_count;
    GLsizei static_index_count;
} LleRippleOverlay;

void lle_ripple_overlay_default_options(LleRippleOverlayOptions *options);

bool lle_ripple_overlay_init(
        LleRippleOverlay *overlay,
        char *error,
        size_t error_size);
/* Set once for the current context. Use NULL render positions and indices to draw it. */
bool lle_ripple_overlay_upload_static_mesh(
        LleRippleOverlay *overlay,
        const float *vertices,
        GLsizei vertex_float_count,
        const uint16_t *indices,
        GLsizei index_count,
        char *error,
        size_t error_size);
void lle_ripple_overlay_destroy(LleRippleOverlay *overlay);
void lle_ripple_overlay_abandon(LleRippleOverlay *overlay);

/*
 * The exact mode is a direct dispatch to lle_ripple_gles_render(). The delta
 * mode requires an initialized overlay and accepts both normal and ink args.
 */
bool lle_ripple_gles_render_normal_variant(
        LleRippleGles *gles,
        LleRippleOverlay *overlay,
        LleRippleNormalCompositeMode mode,
        const LleRippleRenderArgs *args,
        const LleRippleOverlayOptions *options,
        char *error,
        size_t error_size);

#ifdef __cplusplus
}
#endif

#endif

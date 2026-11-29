#include "ripple_gles_overlay.h"

#include "ripple_gles_overlay_shader.h"
#include "ripple_gles_shaders.h"

#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>

static void set_error(char *error, size_t error_size, const char *format, ...) {
    if (error == NULL || error_size == 0) {
        return;
    }
    va_list args;
    va_start(args, format);
    (void) vsnprintf(error, error_size, format, args);
    va_end(args);
}

static void clear_error(char *error, size_t error_size) {
    if (error != NULL && error_size != 0) {
        error[0] = '\0';
    }
}

static void drain_gl_errors(void) {
    /* GLES has a finite error flag set; keep the guard for broken drivers. */
    for (unsigned int count = 0; count < 16U; ++count) {
        if (glGetError() == GL_NO_ERROR) {
            return;
        }
    }
}

static bool capture_gl_error(const char *where, char *error, size_t error_size) {
    const GLenum code = glGetError();
    if (code == GL_NO_ERROR) {
        return true;
    }
    set_error(error, error_size, "%s glError=0x%04x", where, (unsigned int) code);
    drain_gl_errors();
    return false;
}

static GLuint compile_shader(
        GLenum type,
        const char *source,
        const char *label,
        char *error,
        size_t error_size) {
    const GLuint shader = glCreateShader(type);
    if (shader == 0) {
        set_error(error, error_size, "%s glCreateShader returned 0", label);
        return 0;
    }
    glShaderSource(shader, 1, &source, NULL);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled == GL_TRUE) {
        return shader;
    }

    GLchar log[2048];
    GLsizei length = 0;
    log[0] = '\0';
    glGetShaderInfoLog(shader, (GLsizei) sizeof(log), &length, log);
    set_error(error, error_size, "%s compile failed: %s", label, log);
    glDeleteShader(shader);
    return 0;
}

static GLuint create_overlay_program(
        const char *fragment_source,
        const char *label,
        char *error,
        size_t error_size) {
    GLuint vertex = compile_shader(
            GL_VERTEX_SHADER,
            lle_ripple_normal_vertex_shader,
            label,
            error,
            error_size);
    if (vertex == 0) {
        return 0;
    }
    GLuint fragment = compile_shader(
            GL_FRAGMENT_SHADER,
            fragment_source,
            label,
            error,
            error_size);
    if (fragment == 0) {
        glDeleteShader(vertex);
        return 0;
    }

    GLuint program = glCreateProgram();
    if (program == 0) {
        set_error(error, error_size, "overlay-normal glCreateProgram returned 0");
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        return 0;
    }
    glAttachShader(program, vertex);
    glAttachShader(program, fragment);
    glBindAttribLocation(program, 0, "vertex");
    glBindAttribLocation(program, 1, "texCoord");
    glLinkProgram(program);

    GLint linked = GL_FALSE;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    if (linked != GL_TRUE) {
        GLchar log[2048];
        GLsizei length = 0;
        log[0] = '\0';
        glGetProgramInfoLog(program, (GLsizei) sizeof(log), &length, log);
        set_error(error, error_size, "overlay-normal link failed: %s", log);
        glDeleteProgram(program);
        program = 0;
    }
    glDeleteShader(vertex);
    glDeleteShader(fragment);
    return program;
}

void lle_ripple_overlay_default_options(LleRippleOverlayOptions *options) {
    if (options == NULL) {
        return;
    }
    options->mask_low = 0.035f;
    options->mask_high = 0.18f;
    options->opacity = 1.0f;
}

void lle_ripple_overlay_abandon(LleRippleOverlay *overlay) {
    if (overlay != NULL) {
        memset(overlay, 0, sizeof(*overlay));
    }
}

void lle_ripple_overlay_destroy(LleRippleOverlay *overlay) {
    if (overlay == NULL) {
        return;
    }
    if (overlay->normal_program != 0) {
        glDeleteProgram(overlay->normal_program);
    }
    if (overlay->ink_program != 0) {
        glDeleteProgram(overlay->ink_program);
    }
    glDeleteBuffers(1, &overlay->static_position_vbo);
    glDeleteBuffers(1, &overlay->static_index_ibo);
    lle_ripple_overlay_abandon(overlay);
}

static bool find_locations(
        GLuint program, bool with_ink, LleRippleOverlayLocations *locations) {
    locations->position = glGetAttribLocation(program, "aPosition");
    locations->heights = glGetAttribLocation(program, "aHeights");
    locations->mesh_width = glGetUniformLocation(program, "uMESH_SIZE_WIDTH");
    locations->mesh_height = glGetUniformLocation(program, "uMESH_SIZE_HEIGHT");
    locations->detail_width = glGetUniformLocation(program, "uNUM_DETAILS_WIDTH");
    locations->detail_height = glGetUniformLocation(program, "uNUM_DETAILS_HEIGHT");
    locations->refraction = glGetUniformLocation(program, "uRefractiveIndex");
    locations->mvp = glGetUniformLocation(program, "uMVPMatrix");
    locations->alpha_ratio = glGetUniformLocation(program, "alphaRatio1");
    locations->fresnel = glGetUniformLocation(program, "fresnelRatio");
    locations->specular = glGetUniformLocation(program, "specularRatio");
    locations->exponent = glGetUniformLocation(program, "exponent");
    locations->viewport_height = glGetUniformLocation(program, "viewportHeight");
    locations->mask_low = glGetUniformLocation(program, "uOverlayMaskLow");
    locations->mask_high = glGetUniformLocation(program, "uOverlayMaskHigh");
    locations->opacity = glGetUniformLocation(program, "uOverlayOpacity");
    locations->background = glGetUniformLocation(program, "sBGTexture");
    locations->water = glGetUniformLocation(program, "sWaterTexture");
    if (with_ink) {
        locations->ink_scale = glGetUniformLocation(program, "Scale");
        locations->ink_color = glGetUniformLocation(program, "ink_color");
        locations->ink_intensity = glGetUniformLocation(program, "intensity");
        locations->density = glGetUniformLocation(program, "Density");
    }
    return locations->position >= 0 && locations->heights >= 0 && locations->mvp >= 0;
}

bool lle_ripple_overlay_init(
        LleRippleOverlay *overlay,
        char *error,
        size_t error_size) {
    if (overlay == NULL) {
        set_error(error, error_size, "overlay is null");
        return false;
    }
    clear_error(error, error_size);
    drain_gl_errors();
    memset(overlay, 0, sizeof(*overlay));
    overlay->normal_program = create_overlay_program(
            lle_ripple_overlay_normal_fragment_shader,
            "overlay-normal",
            error,
            error_size);
    if (overlay->normal_program == 0) {
        return false;
    }
    overlay->ink_program = create_overlay_program(
            lle_ripple_overlay_ink_fragment_shader,
            "overlay-ink",
            error,
            error_size);
    if (overlay->ink_program == 0) {
        lle_ripple_overlay_destroy(overlay);
        return false;
    }
    if (!find_locations(overlay->normal_program, false, &overlay->normal_locations)
            || !find_locations(overlay->ink_program, true, &overlay->ink_locations)) {
        set_error(error, error_size, "overlay shader locations are inactive");
        lle_ripple_overlay_destroy(overlay);
        return false;
    }
    if (!capture_gl_error("lle_ripple_overlay_init", error, error_size)) {
        lle_ripple_overlay_destroy(overlay);
        return false;
    }
    return true;
}

static bool valid_overlay_options(const LleRippleOverlayOptions *options) {
    return options != NULL
            && isfinite(options->mask_low)
            && isfinite(options->mask_high)
            && isfinite(options->opacity)
            && options->mask_low >= 0.0f
            && options->mask_high > options->mask_low
            && options->opacity >= 0.0f
            && options->opacity <= 1.0f;
}

static bool valid_mesh(const float *vertices, GLsizei vertex_float_count,
        const uint16_t *indices, GLsizei index_count) {
    if (vertices == NULL || indices == NULL || vertex_float_count <= 0
            || vertex_float_count % 3 != 0 || index_count <= 0) {
        return false;
    }
    const GLsizei vertex_count = vertex_float_count / 3;
    for (GLsizei index = 0; index < index_count; ++index) {
        if ((GLsizei) indices[index] >= vertex_count) {
            return false;
        }
    }
    return true;
}

bool lle_ripple_overlay_upload_static_mesh(
        LleRippleOverlay *overlay,
        const float *vertices,
        GLsizei vertex_float_count,
        const uint16_t *indices,
        GLsizei index_count,
        char *error,
        size_t error_size) {
    if (overlay == NULL || overlay->normal_program == 0
            || overlay->static_position_vbo != 0 || overlay->static_index_ibo != 0
            || !valid_mesh(vertices, vertex_float_count, indices, index_count)) {
        set_error(error, error_size, "invalid static ripple mesh");
        return false;
    }

    clear_error(error, error_size);
    drain_gl_errors();
    GLuint buffers[2] = {0, 0};
    glGenBuffers(2, buffers);
    if (buffers[0] == 0 || buffers[1] == 0) {
        glDeleteBuffers(2, buffers);
        set_error(error, error_size, "static ripple buffers unavailable");
        return false;
    }
    glBindBuffer(GL_ARRAY_BUFFER, buffers[0]);
    glBufferData(GL_ARRAY_BUFFER,
            (GLsizeiptr) vertex_float_count * (GLsizeiptr) sizeof(float),
            vertices, GL_STATIC_DRAW);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[1]);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER,
            (GLsizeiptr) index_count * (GLsizeiptr) sizeof(uint16_t),
            indices, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
    if (!capture_gl_error("static ripple mesh upload", error, error_size)) {
        glDeleteBuffers(2, buffers);
        return false;
    }

    overlay->static_position_vbo = buffers[0];
    overlay->static_index_ibo = buffers[1];
    overlay->static_vertex_float_count = vertex_float_count;
    overlay->static_index_count = index_count;
    return true;
}

static bool valid_render_args(
        const LleRippleOverlay *overlay, const LleRippleRenderArgs *args) {
    if (args == NULL
            || args->heights == NULL
            || args->mvp == NULL
            || args->height_float_count != args->vertex_float_count
            || args->viewport_width <= 0
            || args->viewport_height <= 0
            || args->mesh_width <= 0
            || args->mesh_height <= 0
            || args->detail_width <= 0
            || args->detail_height <= 0
            || (args->with_ink
            && (args->density == NULL || args->density->texture == 0
            || args->ink_red <= 0.0f || args->ink_green <= 0.0f
            || args->ink_blue <= 0.0f))) {
        return false;
    }
    if (args->vertices == NULL && args->indices == NULL) {
        return overlay->static_position_vbo != 0 && overlay->static_index_ibo != 0
                && args->vertex_float_count == overlay->static_vertex_float_count
                && args->index_count == overlay->static_index_count;
    }
    return valid_mesh(args->vertices, args->vertex_float_count, args->indices, args->index_count);
}

static void bind_sampler(GLint location, GLenum unit, GLuint texture) {
    glActiveTexture(unit);
    glBindTexture(GL_TEXTURE_2D, texture);
    glUniform1i(location, (GLint) (unit - GL_TEXTURE0));
}

static void cleanup_mesh(const LleRippleOverlayLocations *locations) {
    glDisableVertexAttribArray((GLuint) locations->heights);
    glDisableVertexAttribArray((GLuint) locations->position);
    for (int unit = 2; unit >= 0; --unit) {
        glActiveTexture((GLenum) (GL_TEXTURE0 + unit));
        glBindTexture(GL_TEXTURE_2D, 0);
    }
}

static bool render_transparent_delta(
        LleRippleGles *gles,
        LleRippleOverlay *overlay,
        const LleRippleRenderArgs *args,
        const LleRippleOverlayOptions *options,
        char *error,
        size_t error_size) {
    if (gles == NULL
            || overlay == NULL
            || overlay->normal_program == 0
            || (args != NULL && args->with_ink && overlay->ink_program == 0)
            || gles->position_vbo == 0
            || gles->height_vbo == 0
            || gles->index_ibo == 0
            || gles->background_texture == 0
            || gles->water_texture == 0
            || !valid_render_args(overlay, args)
            || !valid_overlay_options(options)) {
        set_error(error, error_size, "invalid transparent ripple render state");
        return false;
    }

    clear_error(error, error_size);
    drain_gl_errors();
    const GLuint program = args->with_ink
            ? overlay->ink_program : overlay->normal_program;
    const LleRippleOverlayLocations *locations = args->with_ink
            ? &overlay->ink_locations : &overlay->normal_locations;
    const bool use_static_mesh = args->vertices == NULL;
    const GLuint position_vbo = use_static_mesh ? overlay->static_position_vbo : gles->position_vbo;
    const GLuint index_ibo = use_static_mesh ? overlay->static_index_ibo : gles->index_ibo;
    glViewport(0, 0, args->viewport_width, args->viewport_height);
    glUseProgram(program);
    glUniform1f(locations->mesh_width, (GLfloat) args->mesh_width);
    glUniform1f(locations->mesh_height, (GLfloat) args->mesh_height);
    glUniform1f(locations->detail_width, (GLfloat) args->detail_width);
    glUniform1f(locations->detail_height, (GLfloat) args->detail_height);
    glUniform1f(locations->refraction, args->refractive_index);

    glUniformMatrix4fv(locations->mvp, 1, GL_FALSE, args->mvp);

    if (!use_static_mesh) {
        glBindBuffer(GL_ARRAY_BUFFER, position_vbo);
        glBufferData(
                GL_ARRAY_BUFFER,
                (GLsizeiptr) args->vertex_float_count * (GLsizeiptr) sizeof(float),
                args->vertices,
                GL_DYNAMIC_DRAW);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, index_ibo);
        glBufferData(
                GL_ELEMENT_ARRAY_BUFFER,
                (GLsizeiptr) args->index_count * (GLsizeiptr) sizeof(uint16_t),
                args->indices,
                GL_DYNAMIC_DRAW);
    }
    glBindBuffer(GL_ARRAY_BUFFER, gles->height_vbo);
    glBufferData(
            GL_ARRAY_BUFFER,
            (GLsizeiptr) args->height_float_count * (GLsizeiptr) sizeof(float),
            args->heights,
            GL_DYNAMIC_DRAW);
    glVertexAttribPointer((GLuint) locations->heights, 3, GL_FLOAT, GL_FALSE, 0, (const void *) 0);
    glEnableVertexAttribArray((GLuint) locations->heights);
    glBindBuffer(GL_ARRAY_BUFFER, position_vbo);
    glVertexAttribPointer((GLuint) locations->position, 3, GL_FLOAT, GL_FALSE, 0, (const void *) 0);
    glEnableVertexAttribArray((GLuint) locations->position);

    glUniform1f(
            locations->alpha_ratio,
            args->alpha_ratio_1 * args->reflection_ratio);
    glUniform1f(locations->fresnel, args->fresnel_ratio);
    glUniform1f(locations->specular, args->specular_ratio);
    glUniform1f(locations->exponent, args->exponent_ratio);
    glUniform1f(locations->viewport_height, (GLfloat) args->viewport_height);
    glUniform1f(locations->mask_low, options->mask_low);
    glUniform1f(locations->mask_high, options->mask_high);
    glUniform1f(locations->opacity, options->opacity);

    if (args->with_ink) {
        glUniform2f(
                locations->ink_scale,
                1.0f / (float) args->viewport_width,
                1.0f / (float) args->viewport_height);
        const float numerator = 1.5f - args->clear_ink;
        glUniform3f(
                locations->ink_color,
                numerator / args->ink_red - 1.0f,
                numerator / args->ink_green - 1.0f,
                numerator / args->ink_blue - 1.0f);
        glUniform1f(
                locations->ink_intensity,
                args->ink_intensity_a * args->ink_intensity_b);
        bind_sampler(locations->density, GL_TEXTURE2, args->density->texture);
    }

    bind_sampler(locations->background, GL_TEXTURE0, gles->background_texture);
    bind_sampler(locations->water, GL_TEXTURE1, gles->water_texture);

    /*
     * The framebuffer stores premultiplied pixels for later SurfaceFlinger
     * composition. GL blending here would blend the layer with itself; the
     * host clears it to transparent before this draw.
     */
    glDisable(GL_BLEND);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, index_ibo);
    glDrawElements(GL_TRIANGLES, args->index_count, GL_UNSIGNED_SHORT, (const void *) 0);
    cleanup_mesh(locations);
    return capture_gl_error("lle_ripple_overlay_render", error, error_size);
}

bool lle_ripple_gles_render_normal_variant(
        LleRippleGles *gles,
        LleRippleOverlay *overlay,
        LleRippleNormalCompositeMode mode,
        const LleRippleRenderArgs *args,
        const LleRippleOverlayOptions *options,
        char *error,
        size_t error_size) {
    switch (mode) {
        case LLE_RIPPLE_NORMAL_COMPOSITE_SAMSUNG_EXACT:
            return lle_ripple_gles_render(gles, args, error, error_size);
        case LLE_RIPPLE_NORMAL_COMPOSITE_TRANSPARENT_DELTA:
            return render_transparent_delta(
                    gles,
                    overlay,
                    args,
                    options,
                    error,
                    error_size);
        default:
            set_error(error, error_size, "unknown normal compositing mode");
            return false;
    }
}

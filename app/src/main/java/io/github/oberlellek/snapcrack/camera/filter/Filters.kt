package io.github.oberlellek.snapcrack.camera.filter

/**
 * A live camera filter. [body] is GLSL ES 1.00 that defines `vec4 applyFilter(vec2 uv)`, where
 * `uv` is the position in the output image (0..1). The shared helpers in [FilterShaders] are
 * available. Every filter runs entirely on the GPU, for preview, video and photo alike.
 */
data class Filter(val id: String, val displayName: String, val body: String)

object Filters {
    val all: List<Filter> = listOf(
        Filter(
            "original", "Original",
            """
            vec4 applyFilter(vec2 uv) {
                return texture2D(uTexture, vTexCoord);
            }
            """,
        ),
        Filter(
            "noir", "Noir",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = texture2D(uTexture, vTexCoord).rgb;
                float l = smoothstep(0.04, 0.96, luma(c));
                l *= vignette(uv, 0.9);
                l += grain(uv, 0.06);
                return vec4(vec3(l), 1.0);
            }
            """,
        ),
        Filter(
            "vintage", "Vintage",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = saturation(texture2D(uTexture, vTexCoord).rgb, 0.75);
                vec3 sepia = vec3(
                    dot(c, vec3(0.393, 0.769, 0.189)),
                    dot(c, vec3(0.349, 0.686, 0.168)),
                    dot(c, vec3(0.272, 0.534, 0.131)));
                c = mix(c, sepia, 0.55);
                c = c * 0.86 + vec3(0.08, 0.055, 0.03);
                c *= vignette(uv, 0.75);
                c += grain(uv, 0.05);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "golden", "Golden",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = texture2D(uTexture, vTexCoord).rgb;
                c = c * vec3(1.08, 1.0, 0.84) + vec3(0.025, 0.012, 0.0);
                c = contrast(saturation(c, 1.15), 1.05);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "kino", "Kino",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = texture2D(uTexture, vTexCoord).rgb;
                float l = luma(c);
                vec3 teal = c * vec3(0.82, 1.0, 1.1);
                vec3 orange = c * vec3(1.12, 0.98, 0.82);
                c = mix(teal, orange, smoothstep(0.15, 0.75, l));
                c = saturation(contrast(c, 1.12), 1.1);
                c *= vignette(uv, 0.55);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "frost", "Frost",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = saturation(texture2D(uTexture, vTexCoord).rgb, 0.7);
                c = c * vec3(0.9, 1.0, 1.12) + vec3(0.0, 0.02, 0.05);
                c = contrast(c, 1.05);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "pop", "Pop",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = texture2D(uTexture, vTexCoord).rgb;
                c = contrast(saturation(c, 1.55), 1.18);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "pastell", "Pastell",
            """
            vec4 applyFilter(vec2 uv) {
                vec3 c = saturation(texture2D(uTexture, vTexCoord).rgb, 0.8);
                c = c * 0.8 + vec3(0.18, 0.14, 0.17);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "vhs", "VHS",
            """
            vec4 applyFilter(vec2 uv) {
                vec2 s = toScreen(uv);
                vec2 ss = screenSize();
                float band = floor(s.y * 90.0);
                float wobble = (hash12(vec2(band, floor(uTime * 12.0))) - 0.5) * 0.004;
                float tearOn = step(0.97, hash12(vec2(floor(uTime * 5.0), 3.0)));
                float tear = tearOn * smoothstep(0.03, 0.0, abs(s.y - fract(uTime * 0.37))) * 0.03;
                vec2 shift = vec2(wobble + tear, 0.0);
                vec2 ab = vec2(0.0035, 0.0);
                float r = tap(fromScreen(s + shift + ab)).r;
                float g = tap(fromScreen(s + shift)).g;
                float b = tap(fromScreen(s + shift - ab)).b;
                vec3 c = contrast(saturation(vec3(r, g, b), 1.25), 1.08);
                c *= 0.88 + 0.12 * sin(s.y * ss.y * 1.5);
                c += grain(uv, 0.09);
                c *= vignette(uv, 0.8);
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "thermal", "Thermal",
            """
            vec4 applyFilter(vec2 uv) {
                float l = luma(texture2D(uTexture, vTexCoord).rgb);
                vec3 c;
                if (l < 0.25) {
                    c = mix(vec3(0.0, 0.0, 0.2), vec3(0.3, 0.0, 0.6), l / 0.25);
                } else if (l < 0.5) {
                    c = mix(vec3(0.3, 0.0, 0.6), vec3(0.9, 0.0, 0.2), (l - 0.25) / 0.25);
                } else if (l < 0.75) {
                    c = mix(vec3(0.9, 0.0, 0.2), vec3(1.0, 0.7, 0.0), (l - 0.5) / 0.25);
                } else {
                    c = mix(vec3(1.0, 0.7, 0.0), vec3(1.0, 1.0, 0.85), (l - 0.75) / 0.25);
                }
                return vec4(c, 1.0);
            }
            """,
        ),
        Filter(
            "comic", "Comic",
            """
            vec4 applyFilter(vec2 uv) {
                vec2 px = 1.5 / uSize;
                float tl = luma(tap(uv + vec2(-px.x,  px.y)).rgb);
                float t  = luma(tap(uv + vec2( 0.0,   px.y)).rgb);
                float tr = luma(tap(uv + vec2( px.x,  px.y)).rgb);
                float l  = luma(tap(uv + vec2(-px.x,  0.0)).rgb);
                float r  = luma(tap(uv + vec2( px.x,  0.0)).rgb);
                float bl = luma(tap(uv + vec2(-px.x, -px.y)).rgb);
                float b  = luma(tap(uv + vec2( 0.0,  -px.y)).rgb);
                float br = luma(tap(uv + vec2( px.x, -px.y)).rgb);
                float gx = -tl - 2.0 * l - bl + tr + 2.0 * r + br;
                float gy = -tl - 2.0 * t - tr + bl + 2.0 * b + br;
                float edge = smoothstep(0.18, 0.45, length(vec2(gx, gy)));
                vec3 c = saturation(texture2D(uTexture, vTexCoord).rgb, 1.35);
                c = floor(c * 5.0 + 0.5) / 5.0;
                c *= 1.0 - edge * 0.85;
                return vec4(c, 1.0);
            }
            """,
        ),
    )
}

/** Shader sources shared by all filters. */
object FilterShaders {
    const val VERTEX = """
attribute vec4 aPosition;
attribute vec4 aTexCoord;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;
varying vec2 vScreen;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
    vScreen = aTexCoord.xy;
}
"""

    /** Everything a filter body can use. `uv` coordinates are in output-buffer space. */
    const val HEADER = """
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uTexture;
uniform mat4 uTexMatrix;
uniform float uTime;
uniform vec2 uSize;
varying vec2 vTexCoord;
varying vec2 vScreen;

vec4 tap(vec2 uv) {
    return texture2D(uTexture, (uTexMatrix * vec4(uv, 0.0, 1.0)).xy);
}
float luma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}
vec3 saturation(vec3 c, float s) {
    return mix(vec3(luma(c)), c, s);
}
vec3 contrast(vec3 c, float k) {
    return (c - 0.5) * k + 0.5;
}
float vignette(vec2 uv, float strength) {
    vec2 d = uv - 0.5;
    return clamp(1.0 - strength * dot(d, d) * 2.0, 0.0, 1.0);
}
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
float grain(vec2 uv, float amount) {
    return (hash12(uv * uSize + fract(uTime) * 917.0) - 0.5) * amount;
}
// The app is portrait-only. If the buffer is landscape, it is shown rotated by 90 degrees,
// so "horizontal on screen" is the buffer's y axis. These helpers swap axes accordingly.
bool isRotated() {
    return uSize.x > uSize.y;
}
vec2 toScreen(vec2 uv) {
    return isRotated() ? uv.yx : uv;
}
vec2 fromScreen(vec2 s) {
    return isRotated() ? s.yx : s;
}
vec2 screenSize() {
    return isRotated() ? uSize.yx : uSize;
}
"""

    fun fragment(filter: Filter): String = buildString {
        append(HEADER.trimStart())
        append('\n')
        append(filter.body.trimIndent())
        append("\nvoid main() {\n    gl_FragColor = applyFilter(vScreen);\n}\n")
    }
}

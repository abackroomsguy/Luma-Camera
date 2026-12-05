package luma.m43

/**
 * GLES 2/3-compatible per-pixel counterpart of M43Pipeline.pixel().
 * Kept separate so the exact production GLSL can be compiled and compared with
 * the Kotlin reference on a host. Spatial filtering is a separate image stage.
 */
object M43PreviewShader {
    val FUNCTIONS = """
        uniform float m43Strength;
        uniform mat3 m43Matrix;
        uniform vec4 m43Tone;
        uniform vec4 m43Areas;
        uniform vec4 m43Hues;
        uniform float m43Shoulder;
        uniform int m43Transfer;
        #ifdef GL_FRAGMENT_PRECISION_HIGH
        uniform highp sampler2D m43Lut;
        #else
        uniform mediump sampler2D m43Lut;
        #endif
        uniform float m43LutSize;
        uniform vec2 m43LutLayout;

        const vec3 m43Luma = vec3(0.2126, 0.7152, 0.0722);

        float m43DecodeChannel(float value) {
            float v = clamp(value, 0.0, 1.0);
            if (m43Transfer == 2) return v;
            v = floor(v * 4096.0 + 0.5) / 4096.0;
            if (m43Transfer == 1) {
                if (v < 0.081) return v / 4.5;
                return pow((v + 0.099) / 1.099, 1.0 / 0.45);
            }
            if (v <= 0.04045) return v / 12.92;
            return pow((v + 0.055) / 1.055, 2.4);
        }

        float m43EncodeChannel(float value) {
            float v = floor(clamp(value, 0.0, 1.0) * 4096.0 + 0.5) / 4096.0;
            float encoded;
            if (v <= 0.0031308) encoded = 12.92 * v;
            else encoded = 1.055 * pow(v, 1.0 / 2.4) - 0.055;
            // The CPU reference uses a 4097-entry, eight-bit encode table.
            return floor(clamp(encoded, 0.0, 1.0) * 255.0 + 0.5) / 255.0;
        }

        float m43Hue(vec3 rgb) {
            float hi = max(rgb.r, max(rgb.g, rgb.b));
            float lo = min(rgb.r, min(rgb.g, rgb.b));
            float delta = hi - lo;
            if (delta < 0.000001) return 0.0;
            float h;
            if (hi == rgb.r) h = mod((rgb.g - rgb.b) / delta, 6.0);
            else if (hi == rgb.g) h = (rgb.b - rgb.r) / delta + 2.0;
            else h = (rgb.r - rgb.g) / delta + 4.0;
            return mod(h * 60.0 + 360.0, 360.0);
        }

        float m43HueWeight(float hue, float center, float width) {
            float d = abs(mod(hue - center + 540.0, 360.0) - 180.0);
            if (d >= width) return 0.0;
            return 0.5 + 0.5 * cos(3.141592653589793 * d / width);
        }

        bool m43Inside(vec3 rgb) {
            return all(greaterThanEqual(rgb, vec3(0.0))) &&
                all(lessThanEqual(rgb, vec3(1.0)));
        }

        vec3 m43Gamut(vec3 rgb, float luminance) {
            if (m43Inside(rgb)) return rgb;
            float lo = 0.0;
            float hi = 1.0;
            for (int i = 0; i < 12; ++i) {
                float t = (lo + hi) * 0.5;
                if (m43Inside(mix(vec3(luminance), rgb, t))) lo = t;
                else hi = t;
            }
            return clamp(mix(vec3(luminance), rgb, lo), 0.0, 1.0);
        }

        // A 2D atlas keeps custom .cube profiles compatible with the GLES2 fallback.
        // Red varies across a tile, green up it, blue across the tiled slices.
        vec3 m43LutAt(vec3 index) {
            vec2 tile = vec2(mod(index.b, m43LutLayout.x), floor(index.b / m43LutLayout.x));
            vec2 pixel = tile * m43LutSize + index.rg + vec2(0.5);
            return texture2D(m43Lut, pixel / (m43LutLayout * m43LutSize)).rgb;
        }

        vec3 m43SampleLut(vec3 rgb) {
            vec3 position = clamp(rgb, 0.0, 1.0) * (m43LutSize - 1.0);
            vec3 base = min(floor(position), vec3(m43LutSize - 2.0));
            vec3 f = position - base;
            vec3 a = m43LutAt(base);
            vec3 d = m43LutAt(base + vec3(1.0));
            vec3 b;
            vec3 c;
            vec3 result;
            // The same six tetrahedra as M43Lut.sampleInto(), using four taps.
            if (f.r >= f.g && f.g >= f.b) {
                b = m43LutAt(base + vec3(1.0, 0.0, 0.0));
                c = m43LutAt(base + vec3(1.0, 1.0, 0.0));
                result = a + f.r * (b-a) + f.g * (c-b) + f.b * (d-c);
            } else if (f.r >= f.b && f.b >= f.g) {
                b = m43LutAt(base + vec3(1.0, 0.0, 0.0));
                c = m43LutAt(base + vec3(1.0, 0.0, 1.0));
                result = a + f.r * (b-a) + f.b * (c-b) + f.g * (d-c);
            } else if (f.b >= f.r && f.r >= f.g) {
                b = m43LutAt(base + vec3(0.0, 0.0, 1.0));
                c = m43LutAt(base + vec3(1.0, 0.0, 1.0));
                result = a + f.b * (b-a) + f.r * (c-b) + f.g * (d-c);
            } else if (f.b >= f.g && f.g >= f.r) {
                b = m43LutAt(base + vec3(0.0, 0.0, 1.0));
                c = m43LutAt(base + vec3(0.0, 1.0, 1.0));
                result = a + f.b * (b-a) + f.g * (c-b) + f.r * (d-c);
            } else if (f.g >= f.b && f.b >= f.r) {
                b = m43LutAt(base + vec3(0.0, 1.0, 0.0));
                c = m43LutAt(base + vec3(0.0, 1.0, 1.0));
                result = a + f.g * (b-a) + f.b * (c-b) + f.r * (d-c);
            } else {
                b = m43LutAt(base + vec3(0.0, 1.0, 0.0));
                c = m43LutAt(base + vec3(1.0, 1.0, 0.0));
                result = a + f.g * (b-a) + f.r * (c-b) + f.b * (d-c);
            }
            return clamp(result, 0.0, 1.0);
        }

        vec3 m43Apply(vec3 source) {
            if (m43Strength <= 0.0) return source;
            vec3 original = clamp(source, 0.0, 1.0);
            if (m43LutSize >= 2.0)
                return mix(original, m43SampleLut(original), m43Strength);

            vec3 rgb = m43Matrix * vec3(m43DecodeChannel(original.r),
                m43DecodeChannel(original.g), m43DecodeChannel(original.b));
            float luminance = dot(rgb, m43Luma);
            float shoulder = clamp(m43Shoulder, 0.0, 0.65);
            if (luminance > 0.00001 && shoulder > 0.001) {
                float knee = 0.72 - 0.10 * shoulder;
                if (luminance > knee) {
                    float x = (luminance-knee) / (1.0-knee);
                    float e = exp(-2.0 * x);
                    float shaped = (1.0-e) / (1.0+e) / 0.7615941559557649;
                    float y = knee + (1.0-knee) * mix(x, shaped, shoulder);
                    rgb *= y / luminance;
                }
            }

            float y = dot(rgb, m43Luma);
            float cb = (rgb.b-y) / 1.8556;
            float cr = (rgb.r-y) / 1.5748;
            float hue = m43Hue(rgb);
            float skin = m43HueWeight(hue, 30.0, 30.0);
            float foliage = m43HueWeight(hue, 120.0, 58.0);
            float sky = m43HueWeight(hue, 215.0, 48.0);
            bool monochrome = m43Areas.w > 0.5;
            if (monochrome) rgb = vec3(y);
            else {
                float saturation = 1.0 + m43Tone.y + m43Areas.y*foliage + m43Areas.z*sky;
                saturation = 1.0 + (saturation-1.0) * (1.0-0.75*m43Areas.x*skin);
                saturation = clamp(saturation, 0.0, 2.4);
                float angle = (m43Hues.w + m43Hues.x*foliage + m43Hues.y*sky + m43Hues.z*skin)
                    * 0.017453292519943295;
                float c = cos(angle);
                float s = sin(angle);
                vec2 chroma = vec2(cb*c-cr*s, cb*s+cr*c) * saturation;
                rgb.r = y + 1.5748*chroma.y;
                rgb.b = y + 1.8556*chroma.x;
                rgb.g = (y-0.2126*rgb.r-0.0722*rgb.b) / 0.7152;
            }
            rgb = m43Gamut(rgb, y);
            rgb = vec3(m43EncodeChannel(rgb.r), m43EncodeChannel(rgb.g), m43EncodeChannel(rgb.b));

            float ey = dot(rgb, m43Luma);
            float ny = ey;
            if (m43Tone.x > 0.0) {
                float smoothValue = ey*ey*(3.0-2.0*ey);
                ny = ey + m43Tone.x*0.28*(smoothValue-ey);
            } else if (m43Tone.x < 0.0) ny = 0.5 + (ey-0.5)*(1.0+m43Tone.x*0.55);
            ny += m43Tone.z*0.14*ey*(1.0-ey)*(1.0-ey);
            ny += m43Tone.w*0.14*ey*ey*(1.0-ey);
            ny = clamp(ny, 0.0, 1.0);
            if (monochrome || ey <= 0.0001) rgb = vec3(ny);
            else rgb = clamp(rgb*(ny/ey), 0.0, 1.0);
            return mix(original, rgb, m43Strength);
        }
    """.trimIndent()
}

package com.example.gyroremote

import android.opengl.GLES20

/** Малює сітку кімнати: напівпрозорі кольорові квадратики з яскравим краєм. Лише з потоку GL. */
class GridPicture {
    private var program = 0
    private var buffer = 0
    private var shown: Scan.Mesh? = null

    fun create() {
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, """
            uniform mat4 m; uniform vec3 e;
            attribute vec3 p; attribute vec4 n; attribute vec4 k;
            varying float s; varying vec3 color; varying vec2 uv;
            void main() {
                gl_Position = m * vec4(p, 1.0);
                s = dot(n.xyz, e - p);
                color = k.rgb;
                uv = vec2(n.w, k.w);
            }"""))
        // край квадратика - щонайменше півтора пікселя, щоб сітку було видно й здалеку
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_standard_derivatives : enable
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform float a; uniform float h;
            varying float s; varying vec3 color; varying vec2 uv;
            void main() {
                if (h > 0.5 && s < 0.0) discard;
                float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
                float line = 1.0 - step(0.06, edge);
                #ifdef GL_OES_standard_derivatives
                float w = max(fwidth(uv.x), fwidth(uv.y));
                line = max(line, 1.0 - smoothstep(0.8 * w, 1.8 * w, edge)) * (1.0 - 0.6 * smoothstep(0.12, 0.35, w));
                #endif
                gl_FragColor = vec4(color, a * mix(0.34, 1.0, line));
            }"""))
        GLES20.glLinkProgram(program)
        val b = IntArray(1)
        GLES20.glGenBuffers(1, b, 0)
        buffer = b[0]
        shown = null
    }

    private fun shader(type: Int, code: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, code.trimIndent())
        GLES20.glCompileShader(s)
        return s
    }

    /**
     * matrix - з карти на екран; alpha - 0..1. eye - звідки дивимось збоку: тоді стіни,
     * повернуті до нас спиною, ховаємо, як у ляльковому будинку. null - ми всередині кімнати.
     */
    fun draw(mesh: Scan.Mesh, matrix: FloatArray, alpha: Float, eye: Vec? = null) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffer)
        if (mesh !== shown) {                                // нова сітка один раз їде у відеокарту
            shown = mesh
            mesh.data.position(0)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, mesh.vertices * 20, mesh.data, GLES20.GL_STATIC_DRAW)
        }
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "h"), if (eye == null) 0f else 1f)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(program, "e"), (eye?.x ?: 0.0).toFloat(), (eye?.y ?: 0.0).toFloat(), (eye?.z ?: 0.0).toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "a"), alpha)
        val p = GLES20.glGetAttribLocation(program, "p")
        val n = GLES20.glGetAttribLocation(program, "n")
        val k = GLES20.glGetAttribLocation(program, "k")
        GLES20.glVertexAttribPointer(p, 3, GLES20.GL_FLOAT, false, 20, 0)
        GLES20.glVertexAttribPointer(n, 4, GLES20.GL_BYTE, true, 20, 12)
        GLES20.glVertexAttribPointer(k, 4, GLES20.GL_UNSIGNED_BYTE, true, 20, 16)
        for (i in listOf(p, n, k)) GLES20.glEnableVertexAttribArray(i)

        // спершу лише глибина, потім колір: видно тільки найближчу поверхню, без каші з дальніх
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glColorMask(false, false, false, false)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.vertices)
        GLES20.glColorMask(true, true, true, true)
        GLES20.glDepthMask(false)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.vertices)

        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        for (i in listOf(p, n, k)) GLES20.glDisableVertexAttribArray(i)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)       // картинка камери малюється без буфера
    }
}

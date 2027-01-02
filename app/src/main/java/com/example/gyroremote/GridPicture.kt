package com.example.gyroremote

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Малює 3D-сітку кімнати: кожен вид поверхні своїм кольором. Викликати лише з потоку GL. */
class GridPicture {
    companion object {
        // горизонтальне - бірюзове, вертикальне - фіолетове, кругле - помаранчеве
        val COLORS = mapOf(
            Scan.Kind.FLAT to 0xFF2EE6A6.toInt(), Scan.Kind.WALL to 0xFFB57BFF.toInt(), Scan.Kind.ROUND to 0xFFFFA726.toInt()
        )
    }

    private class Part(val data: FloatBuffer, val count: Int, val mode: Int, val kind: Scan.Kind)

    private var program = 0
    private var parts = listOf<Part>()
    private var shown: Scan.Mesh? = null

    fun create() {
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, 
            "uniform mat4 m; uniform vec3 e; attribute vec3 p; attribute vec3 n; varying float s;" +
                "void main() { gl_Position = m * vec4(p, 1.0); s = dot(n, e - p); }"))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, 
            "precision mediump float; uniform vec4 c; uniform float h; varying float s;" +
                "void main() { if (h > 0.5 && s < 0.0) discard; gl_FragColor = c; }"))
        GLES20.glLinkProgram(program)
        shown = null
    }

    private fun shader(type: Int, code: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, code)
        GLES20.glCompileShader(s)
        return s
    }

    private fun buffer(v: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v)
            position(0)
        }

    /**
     * matrix - з карти на екран; alpha - 0..1. eye - звідки дивимось збоку: тоді стіни,
     * повернуті до нас спиною, ховаємо, як у ляльковому будинку. null - ми всередині кімнати.
     */
    fun draw(mesh: Scan.Mesh, matrix: FloatArray, alpha: Float, eye: Vec? = null) {
        if (mesh !== shown) {
            shown = mesh
            parts = mesh.fills.map { Part(buffer(it.value), it.value.size / 6, GLES20.GL_TRIANGLES, it.key) } +
                mesh.lines.map { Part(buffer(it.value), it.value.size / 6, GLES20.GL_LINES, it.key) }
        }
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "h"), if (eye == null) 0f else 1f)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(program, "e"), (eye?.x ?: 0.0).toFloat(), (eye?.y ?: 0.0).toFloat(), (eye?.z ?: 0.0).toFloat())
        val color = GLES20.glGetUniformLocation(program, "c")
        val p = GLES20.glGetAttribLocation(program, "p")
        val n = GLES20.glGetAttribLocation(program, "n")
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        // ближчі стіни закривають дальні: спершу пишемо глибину заливки, трохи відсунувши її від ліній
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL)
        GLES20.glPolygonOffset(1.5f, 2f)
        GLES20.glLineWidth(3f)
        GLES20.glEnableVertexAttribArray(p)
        GLES20.glEnableVertexAttribArray(n)
        for (part in parts) {
            if (part.count == 0) continue
            val c = COLORS.getValue(part.kind)
            val a = if (part.mode == GLES20.GL_LINES) alpha else alpha * 0.22f
            GLES20.glUniform4f(color, (c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f, a)
            part.data.position(0)
            GLES20.glVertexAttribPointer(p, 3, GLES20.GL_FLOAT, false, 24, part.data)
            part.data.position(3)
            GLES20.glVertexAttribPointer(n, 3, GLES20.GL_FLOAT, false, 24, part.data)
            GLES20.glDrawArrays(part.mode, 0, part.count)
        }
        GLES20.glDisableVertexAttribArray(p)
        GLES20.glDisableVertexAttribArray(n)
        GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
    }
}

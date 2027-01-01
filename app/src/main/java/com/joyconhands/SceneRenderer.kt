package com.joyconhands

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Программный 3D-рендерер на Canvas: рисует меши треугольниками/квадрами
 * с сортировкой по глубине, cel-shading и мультяшным контуром.
 */
class SceneRenderer(private val density: Float) {

    private class RenderFace(var face: Face3? = null, var depth: Float = 0f, var outline: Float = 0f)

    private val platformMesh = Mesh3D()
    private val gloveLeftMesh = Mesh3D()
    private val gloveRightMesh = Mesh3D()
    private val bodiesMesh = Mesh3D()

    private val platformFaces = ArrayList<Face3>()

    private val faceSlots = ArrayList<RenderFace>()
    private val activeSlots = ArrayList<RenderFace>()
    private val faceComparator = Comparator<RenderFace> { a, b -> b.depth.compareTo(a.depth) }

    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF141A26.toInt()
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val pGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x557FB3D5
    }
    private val pShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x66000000
    }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val pTextSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC9D4E5.toInt() }
    private val pHudBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD00C1220.toInt() }
    private val path = Path()
    private val px = FloatArray(4)
    private val py = FloatArray(4)

    private var bgHeight = -1f
    private var bgShader: LinearGradient? = null

    private val lightDir = V3(0.35f, 0.8f, 0.5f).norm()

    private var platformHalfX = 2.4f
    private var platformHalfZ = 1.7f

    init {
        rebuildPlatform()
    }

    private fun rebuildPlatform() {
        platformMesh.clear()
        MeshFactory.buildPlatform(platformHalfX, platformHalfZ, 0.18f, platformMesh)
        platformFaces.clear()
        platformFaces.addAll(platformMesh.faces)
    }

    fun draw(
        canvas: Canvas,
        camera: Camera,
        leftHand: Hand3D,
        rightHand: Hand3D,
        world: PhysicsWorld,
        gloveScale: Float = 1f
    ) {
        platformHalfX = world.arenaHalfX
        platformHalfZ = world.arenaHalfZ
        if (platformMesh.faces.isEmpty()) rebuildPlatform()

        drawBackground(canvas, camera.width, camera.height)

        // Платформа рисуется первой (она ниже всех объектов).
        for (f in platformFaces) drawFace(canvas, camera, f, outline = 1.6f * density)
        drawGrid(canvas, camera)
        drawBlobShadows(canvas, camera, world, leftHand, rightHand, gloveScale)

        // Перестраиваем динамические меши.
        gloveLeftMesh.clear()
        MeshFactory.buildGlove(leftHand, gloveLeftMesh)
        gloveRightMesh.clear()
        MeshFactory.buildGlove(rightHand, gloveRightMesh)
        bodiesMesh.clear()
        for (b in world.bodies) {
            when (val s = b.shape) {
                is Shape.Sphere -> MeshFactory.buildSphere(b, bodiesMesh)
                is Shape.Box -> MeshFactory.buildBox(b, s.hx, s.hy, s.hz, MeshFactory.COL_CUBE, bodiesMesh)
                is Shape.TriPrism -> MeshFactory.buildTriPrism(b, s.radius, s.halfY, bodiesMesh)
            }
        }

        // Собираем все динамические грани (тела + руки) и сортируем по глубине.
        activeSlots.clear()
        var slotCount = 0

        fun pushMesh(mesh: Mesh3D, outline: Float) {
            for (face in mesh.faces) {
                val slot = if (slotCount < faceSlots.size) faceSlots[slotCount] else {
                    RenderFace().also { faceSlots.add(it) }
                }
                slot.face = face
                slot.depth = camera.depth(face.center)
                slot.outline = outline
                activeSlots.add(slot)
                slotCount++
            }
        }

        pushMesh(bodiesMesh, 1.8f * density)
        pushMesh(gloveLeftMesh, 2.1f * density)
        pushMesh(gloveRightMesh, 2.1f * density)

        activeSlots.sortWith(faceComparator)
        for (slot in activeSlots) {
            val face = slot.face ?: continue
            drawFace(canvas, camera, face, slot.outline)
        }
        activeSlots.clear()
    }

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        if (h != bgHeight) {
            bgHeight = h
            bgShader = LinearGradient(
                0f, 0f, 0f, h,
                0xFF0B1020.toInt(), 0xFF1E3258.toInt(),
                Shader.TileMode.CLAMP
            )
        }
        pFill.shader = bgShader
        canvas.drawRect(0f, 0f, w, h, pFill)
        pFill.shader = null
    }

    private fun drawGrid(canvas: Canvas, camera: Camera) {
        pGrid.strokeWidth = 1.1f * density
        val y = 0.004f
        val step = 0.4f
        var x = -platformHalfX
        while (x <= platformHalfX + 0.001f) {
            drawLine3D(canvas, camera, V3(x, y, -platformHalfZ), V3(x, y, platformHalfZ))
            x += step
        }
        var z = -platformHalfZ
        while (z <= platformHalfZ + 0.001f) {
            drawLine3D(canvas, camera, V3(-platformHalfX, y, z), V3(platformHalfX, y, z))
            z += step
        }
    }

    private fun drawLine3D(canvas: Canvas, camera: Camera, a: V3, b: V3) {
        val pa = camera.project(a) ?: return
        val pb = camera.project(b) ?: return
        canvas.drawLine(pa.x, pa.y, pb.x, pb.y, pGrid)
    }

    private fun drawBlobShadows(
        canvas: Canvas,
        camera: Camera,
        world: PhysicsWorld,
        leftHand: Hand3D,
        rightHand: Hand3D,
        gloveScale: Float
    ) {
        for (b in world.bodies) {
            val height = b.pos.y
            if (height < -0.5f) continue
            val r = b.boundRadius * (1.25f + (height * 0.12f).coerceIn(0f, 0.5f))
            drawContactShadow(canvas, camera, b.pos.x, b.pos.z, r, height)
        }
        drawContactShadow(canvas, camera, leftHand.worldPos.x, leftHand.worldPos.z, 0.34f * gloveScale, leftHand.worldPos.y)
        drawContactShadow(canvas, camera, rightHand.worldPos.x, rightHand.worldPos.z, 0.34f * gloveScale, rightHand.worldPos.y)
    }

    /** Контактная тень на плоскости сетки (y = 0). */
    private fun drawContactShadow(
        canvas: Canvas,
        camera: Camera,
        x: Float,
        z: Float,
        radius: Float,
        height: Float
    ) {
        val c = camera.project(V3(x, 0.006f, z)) ?: return
        val ex = camera.project(V3(x + radius, 0.006f, z)) ?: return
        val ez = camera.project(V3(x, 0.006f, z + radius)) ?: return
        val rx = kotlin.math.abs(ex.x - c.x).coerceAtLeast(1f)
        val ry = kotlin.math.abs(ez.y - c.y).coerceAtLeast(1f)
        val h = height.coerceAtLeast(0f)
        val alpha = (150f / (1f + h * 0.9f)).toInt().coerceIn(25, 150)
        pShadow.color = (alpha shl 24) or 0x000000
        canvas.drawOval(c.x - rx, c.y - ry, c.x + rx, c.y + ry, pShadow)
    }

    private fun drawFace(canvas: Canvas, camera: Camera, face: Face3, outline: Float) {
        val n = face.verts.size
        for (i in 0 until n) {
            val p = camera.project(face.verts[i]) ?: return
            px[i] = p.x
            py[i] = p.y
        }
        val center = face.center
        val toCam = (camera.pos - center).normOr(V3.FWD)
        var normal = face.normal()
        if (normal.dot(toCam) < 0f) normal = -normal
        val diffuse = normal.dot(lightDir).coerceIn(0f, 1f)
        // Ступенчатый cel-shading для мультяшного вида.
        val factor = when {
            diffuse > 0.72f -> 1.04f
            diffuse > 0.34f -> 0.86f
            else -> 0.68f
        }
        // Лёгкий контровой свет.
        val rim = (1f - normal.dot(toCam).coerceIn(0f, 1f)).let { it * it * it * 0.12f }
        pFill.color = shadeColor(face.color, factor + rim)
        pFill.style = Paint.Style.FILL

        path.reset()
        path.moveTo(px[0], py[0])
        for (i in 1 until n) path.lineTo(px[i], py[i])
        path.close()
        canvas.drawPath(path, pFill)

        pOutline.strokeWidth = outline
        canvas.drawPath(path, pOutline)
    }

    private fun shadeColor(color: Int, factor: Float): Int {
        val r = ((color shr 16 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val g = ((color shr 8 and 0xFF) * factor).toInt().coerceIn(0, 255)
        val b = ((color and 0xFF) * factor).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun drawHud(canvas: Canvas, lines: List<Pair<String, Boolean>>, w: Float, h: Float) {
        val d = density
        val pad = 8f * d
        val left = 12f * d
        val top = 12f * d
        pText.textSize = 12f * d
        pTextSmall.textSize = 10f * d
        var maxW = 0f
        for ((text, big) in lines) {
            val paint = if (big) pText else pTextSmall
            maxW = max(maxW, paint.measureText(text))
        }
        val lineH = 15f * d
        val boxH = pad * 2f + lines.size * lineH - 3f * d
        canvas.drawRoundRect(
            left, top, left + maxW + pad * 2f, top + boxH,
            9f * d, 9f * d, pHudBg
        )
        var y = top + pad + 11f * d
        for ((text, big) in lines) {
            canvas.drawText(text, left + pad, y, if (big) pText else pTextSmall)
            y += lineH
        }
    }
}

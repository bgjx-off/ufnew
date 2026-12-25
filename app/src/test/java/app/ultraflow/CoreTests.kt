package app.ultraflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTests {
    init { loadEffects() }

    @Test fun keyframesInterpolateLinearly() {
        val a = AnimatedFloat(0f)
        a.keys.add(Key(0, 0f)); a.keys.add(Key(1_000_000, 100f))
        assertEquals(50f, a.at(500_000), 0.01f)
        assertEquals(0f, a.at(-5), 0.01f)
        assertEquals(100f, a.at(2_000_000), 0.01f)
    }

    @Test fun holdEasingStaysUntilNextKey() {
        val a = AnimatedFloat(0f)
        a.keys.add(Key(0, 10f, Easing(EaseType.HOLD))); a.keys.add(Key(1_000_000, 20f))
        assertEquals(10f, a.at(999_000), 0.01f)
        assertEquals(20f, a.at(1_000_000), 0.01f)
    }

    @Test fun bezierEasingHitsEndpointsAndIsMonotonic() {
        val e = Easing(EaseType.EASE_IN_OUT)
        assertEquals(0f, e.apply(0f), 1e-4f); assertEquals(1f, e.apply(1f), 1e-4f)
        var prev = -1f
        for (i in 0..20) { val v = e.apply(i / 20f); assertTrue(v >= prev - 1e-4f); prev = v }
    }

    @Test fun toggleKeyAddsAndRemoves() {
        val a = AnimatedFloat(5f)
        assertTrue(a.toggleKey(300_000, 20_000))
        assertTrue(a.animated)
        assertFalse(a.toggleKey(310_000, 20_000))
        assertFalse(a.animated)
    }

    @Test fun setAtOnAnimatedTrackCreatesKeys() {
        val a = AnimatedFloat(0f)
        a.setAt(0, 1f, 1000)           // static: changes base
        assertEquals(1f, a.base, 0f); assertFalse(a.animated)
        a.toggleKey(0, 1000); a.setAt(500_000, 9f, 1000)
        assertEquals(2, a.keys.size)
        assertEquals(5f, a.at(250_000), 0.01f)
    }

    @Test fun cropToPreservesCurveAtBoundaries() {
        val a = AnimatedFloat(0f)
        a.keys.add(Key(0, 0f)); a.keys.add(Key(1_000_000, 100f))
        a.cropTo(250_000, 750_000)
        assertEquals(25f, a.at(0), 0.01f)
        assertEquals(75f, a.at(500_000), 0.01f)
    }

    @Test fun projectDurationIsDerivedFromLayers() {
        val p = Project()
        assertEquals(0L, p.durationUs)
        val l = Layer(type = LayerType.SHAPE); l.startUs = 2_000_000; l.durationUs = 3_000_000
        p.layers.add(l)
        assertEquals(5_000_000L, p.durationUs)
    }

    @Test fun deepCopyIsIndependent() {
        val p = Project(); val l = Layer(type = LayerType.SHAPE); l.posX.base = 3f
        l.effects.add(EffectsLibrary.byId("blur.gaussian")!!.newInstance()); p.layers.add(l)
        val c = p.deepCopy()
        l.posX.base = 99f; l.effects[0].params["radius"]!!.base = 77f
        assertEquals(3f, c.layers[0].posX.base, 0f)
        assertEquals(16f, c.layers[0].effects[0].params["radius"]!!.base, 0f)
    }
}

class GeometryTests {
    init { loadEffects() }

    private fun shapeLayer(): Layer { val l = Layer(type = LayerType.SHAPE); l.shape = ShapeSpec(ShapeKind.RECT, 200f, 100f); return l }

    @Test fun defaultLayerIsCentred() {
        val xf = Geo.transform(shapeLayer(), null, 0, 1080, 1920)!!
        val k = xf.corners()
        assertEquals(-100f, k[0], 0.01f); assertEquals(-50f, k[1], 0.01f)
        assertEquals(100f, k[4], 0.01f); assertEquals(50f, k[5], 0.01f)
        assertTrue(xf.contains(0f, 0f)); assertFalse(xf.contains(150f, 0f))
    }

    @Test fun rotationIsClockwiseAboutCentre() {
        val l = shapeLayer(); l.rotation.base = 90f
        val k = Geo.transform(l, null, 0, 1080, 1920)!!.corners()
        // top-left corner (-100,-50) rotates 90° clockwise to (50,-100)
        assertEquals(50f, k[0], 0.01f); assertEquals(-100f, k[1], 0.01f)
    }

    @Test fun anchorPointKeepsAnchorAtPosition() {
        val l = shapeLayer(); l.anchorX.base = 0f; l.anchorY.base = 0f; l.posX.base = 10f; l.posY.base = 20f
        val k = Geo.transform(l, null, 0, 1080, 1920)!!.corners()
        assertEquals(10f, k[0], 0.01f); assertEquals(20f, k[1], 0.01f)     // top-left sits on the position
        assertEquals(210f, k[2], 0.01f)
    }

    @Test fun scaleAndCropChangeSize() {
        val l = shapeLayer(); l.scaleX.base = 2f; l.cropR.base = 0.5f
        val xf = Geo.transform(l, null, 0, 1080, 1920)!!
        assertEquals(100f, xf.cw, 0.01f)
        val k = xf.corners()
        assertEquals(200f, k[2] - k[0], 0.01f)
    }

    @Test fun mediaIsFittedIntoCanvasPreservingAspect() {
        val l = Layer(type = LayerType.VIDEO)
        val m = MediaRef(kind = MediaKind.VIDEO, name = "v", width = 1920, height = 1080)
        val s = Geo.baseSize(l, m, 1080, 1920)!!
        assertEquals(1080f, s[0], 0.01f); assertEquals(607.5f, s[1], 0.01f)
    }
}

class EffectsLibraryTests {
    init { loadEffects() }

    @Test fun idsAreUniqueAndComplete() {
        val ids = EffectsLibrary.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (c in listOf("Stylize", "Text", "Distortion", "Blur", "Motion", "Visual")) assertTrue(EffectsLibrary.inCategory(c).isNotEmpty())
        for (n in listOf("Tiles", "Text Animation", "Wave Warp", "Motion Blur", "Gaussian Blur", "Oscillate")) assertTrue("missing $n", EffectsLibrary.all.any { it.name == n })
    }

    @Test fun parametersAreWellFormed() {
        for (d in EffectsLibrary.all) {
            assertTrue(d.id, d.params.isNotEmpty())
            for (p in d.params) assertTrue("${d.id}.${p.key}", p.def >= p.min && p.def <= p.max && p.max > p.min)
            assertTrue(d.id, d.special != null || d.passes.isNotEmpty())
            for (i in d.passes.indices) assertTrue(EffectsEngine.fragmentSource(d, i).contains("vec4 fx(vec2 uv)"))
        }
    }

    @Test fun newInstanceUsesDefaults() {
        val d = EffectsLibrary.byId("visual.glow")!!
        val inst = d.newInstance()
        assertEquals(d.params.size, inst.params.size)
        assertEquals(rgbToFloat(0xFFFFFF), inst.params["color"]!!.base, 0f)
    }
}

class SerializationTests {
    init { loadEffects() }

    @Test fun projectRoundTripsThroughJson() {
        val p = Project(name = "Test", width = 720, height = 1280, fps = 24)
        p.media.add(MediaRef(id = "m1", kind = MediaKind.VIDEO, name = "clip.mp4", path = "/x/clip.mp4", width = 1920, height = 1080, durationUs = 9_000_000, hasAudio = true))
        val l = Layer(type = LayerType.VIDEO); l.mediaId = "m1"; l.startUs = 1_000_000; l.durationUs = 4_000_000; l.sourceInUs = 500_000; l.speed = 2f
        l.posX.keys.add(Key(0, 0f, Easing(EaseType.BEZIER, 0.1f, 0.2f, 0.3f, 0.9f))); l.posX.keys.add(Key(2_000_000, 100f))
        l.posX.base = 0f; l.flipH = true; l.blend = BlendMode.SCREEN; l.boxW = 400f; l.boxH = 300f
        val fx = EffectsLibrary.byId("blur.gaussian")!!.newInstance(); fx.params["radius"]!!.base = 33f; fx.enabled = false
        l.effects.add(fx); p.layers.add(l)
        val t = Layer(type = LayerType.TEXT); t.text = TextSpec("Hello\nWorld", "inter", 80f, 0xFF123456.toInt(), 0, true, true, 500f, 0.1f); p.layers.add(t)

        val back = ProjectJson.fromJson(org.json.JSONObject(ProjectJson.toJson(p).toString()))
        assertEquals("Test", back.name); assertEquals(720, back.width); assertEquals(24, back.fps)
        assertEquals(2, back.layers.size); assertEquals(1, back.media.size)
        val bl = back.layers[0]
        assertEquals(2f, bl.speed, 0f); assertEquals(500_000L, bl.sourceInUs); assertTrue(bl.flipH); assertEquals(BlendMode.SCREEN, bl.blend)
        assertEquals(2, bl.posX.keys.size); assertEquals(EaseType.BEZIER, bl.posX.keys[0].easing.type); assertEquals(0.9f, bl.posX.keys[0].easing.y2, 1e-4f)
        assertEquals(33f, bl.effects[0].params["radius"]!!.base, 0f); assertFalse(bl.effects[0].enabled)
        assertEquals(TextSpec("Hello\nWorld", "inter", 80f, 0xFF123456.toInt(), 0, true, true, 500f, 0.1f), back.layers[1].text)
        assertEquals(p.durationUs, back.durationUs)
    }

    @Test fun unknownEffectsAreDroppedNotFatal() {
        val j = org.json.JSONObject("""{"id":"a","name":"x","width":100,"height":100,"fps":30,"layers":[{"type":"SHAPE","id":"l","start":0,"dur":1000000,"effects":[{"effect":"nope.nothing"}]}]}""")
        val p = ProjectJson.fromJson(j)
        assertEquals(1, p.layers.size); assertTrue(p.layers[0].effects.isEmpty())
    }
}

class ImporterTests {
    init { loadEffects() }

    private val scene = """<?xml version="1.0" encoding="utf-8"?>
<scene title="My Edit" width="1080" height="1920" fps="30.0" totalTime="6000" bgcolor="#ff101010">
  <media uri="amproj:vid.mp4" filename="vid.mp4" type="video/mp4" width="1920" height="1080" duration="8000000" />
  <media uri="amproj:pic.png" filename="pic.png" type="image/png" width="500" height="500" />
  <shape id="1" label="Clip" startTime="0" endTime="4000" fillType="media" fillVideo="amproj:vid.mp4" mediaFillMode="fill" inTime="1000" speed="1.0" blending="screen">
    <property name="size" type="vec2" value="1080.0,1920.0" />
    <transform>
      <location value="540.0,960.0,0.0"><kf t="0.0" v="540.0,960.0,0.0" e="linear" /><kf t="1.0" v="740.0,960.0,0.0" e="cubicBezier 0.42 0 0.58 1" /></location>
      <scale value="1.0,1.0" />
      <rotation value="-15.0" />
      <opacity value="0.5" />
    </transform>
    <effect id="com.alightcreative.effects.gaussianblur3"><property name="radius" type="float" value="12.0" /></effect>
    <effect id="com.alightcreative.effects.shake2"><property name="mag" type="float" value="30.0" /><property name="freq" type="float" value="4.0" /></effect>
    <effect id="com.alightcreative.effects.totallyunknown1" />
  </shape>
  <shape id="2" startTime="1000" endTime="3000" fillType="color" s=".rect"><property name="size" type="vec2" value="200.0,100.0" /><fillColor value="#ffff0000" /></shape>
  <text id="3" startTime="0" endTime="2000" size="80" font="googlefonts?name=Poppins&amp;weight=700"><content>Hello</content><transform><location value="540.0,300.0,0.0" /></transform></text>
  <audio id="4" startTime="0" endTime="3000" src="amproj:missing.mp3" />
  <camera id="5" startTime="0" endTime="1000" />
</scene>"""

    private fun convert(): Pair<Project, ImportReport> {
        val c = SceneConverter { d ->
            val kind = if (d.attr("type")!!.startsWith("video")) MediaKind.VIDEO else MediaKind.IMAGE
            MediaRef(kind = kind, name = d.attr("filename")!!, originalUri = d.attr("uri")!!, width = d.attr("width")!!.toInt(), height = d.attr("height")!!.toInt(),
                durationUs = d.attr("duration")?.toLong() ?: 0L, path = "/x/" + d.attr("filename"))
        }
        val p = c.convert(XNode.parse(scene)); return p to c.report
    }

    @Test fun readsProjectSettings() {
        val (p, _) = convert()
        assertEquals("My Edit", p.name); assertEquals(1080, p.width); assertEquals(1920, p.height); assertEquals(30, p.fps)
        assertEquals(0xFF101010.toInt(), p.bgColor)
    }

    @Test fun convertsLayersInStackOrderAndSkipsUnsupported() {
        val (p, r) = convert()
        assertEquals(listOf(LayerType.VIDEO, LayerType.SHAPE, LayerType.TEXT), p.layers.map { it.type })   // audio has no declared media, camera unsupported
        assertEquals(1, r.unsupportedLayers["camera"])
        assertEquals(1, r.unsupportedEffects["totallyunknown1"])
    }

    @Test fun mapsTimingTransformAndKeyframes() {
        val (p, r) = convert()
        val v = p.layers[0]
        assertEquals(0L, v.startUs); assertEquals(4_000_000L, v.durationUs); assertEquals(1_000_000L, v.sourceInUs)
        assertEquals(BlendMode.SCREEN, v.blend)
        assertEquals(0f, v.posX.at(0), 0.01f)                 // 540 - 1080/2
        assertEquals(200f, v.posX.at(4_000_000), 0.01f)       // 740 - 540
        assertEquals(EaseType.BEZIER, v.posX.keys[0].easing.type)
        assertEquals(0f, v.posY.at(0), 0.01f)
        assertEquals(15f, v.rotation.base, 0.01f)             // sign convention
        assertEquals(0.5f, v.opacity.base, 0.001f)
        assertTrue(r.keyframes >= 2)
        // media filled into a 1080x1920 box with "fill": cropped, not stretched
        assertEquals(1080f * 1920f / 1080f * 1f, v.boxH, 1f)
        assertTrue(v.cropL.base > 0f)
    }

    @Test fun mapsEffectsAndShapesAndText() {
        val (p, _) = convert()
        val v = p.layers[0]
        assertEquals(listOf("blur.gaussian", "motion.shake"), v.effects.map { it.effectId })
        assertEquals(12f, v.effects[0].params["radius"]!!.base, 0.01f)
        assertEquals(30f, v.effects[1].params["amplitude"]!!.base, 0.01f)
        val s = p.layers[1]
        assertEquals(0xFFFF0000.toInt(), s.shape!!.color); assertEquals(200f, s.shape!!.w, 0.01f); assertEquals(1_000_000L, s.startUs)
        val t = p.layers[2]
        assertEquals("Hello", t.text!!.text); assertEquals("poppins", t.text!!.fontKey); assertTrue(t.text!!.bold)
        assertEquals(-660f, t.posY.base, 0.01f)
    }

    @Test(expected = ImportException::class) fun rejectsNonSceneXml() { SceneConverter { null }.convert(XNode.parse("<foo/>")) }
}

class ZipImportTests {
    init { loadEffects() }

    private fun tempDir(): java.io.File = java.nio.file.Files.createTempDirectory("uf").toFile()

    @Test fun importsPackageWithManifestAndMedia() {
        val dir = tempDir()
        val alm = java.io.File(dir, "test.alm")
        val xml = """<scene title="Pkg" width="720" height="1280" fps="30" totalTime="3000">
          <media uri="amproj:abc123" sig="sig1" filename="photo.png" type="image/png" width="64" height="64" />
          <media uri="amproj:gone.png" filename="gone.png" type="image/png" width="10" height="10" />
          <shape id="1" startTime="0" endTime="3000" fillType="media" fillImage="amproj:abc123"><property name="size" type="vec2" value="720,720"/></shape>
          <shape id="2" startTime="0" endTime="3000" fillType="media" fillImage="amproj:gone.png"/>
        </scene>"""
        java.util.zip.ZipOutputStream(alm.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("manifest.txt")); z.write("sig1:x:media/abc123.png\n".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("project.xml")); z.write(xml.toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("media/abc123.png")); z.write(byteArrayOf(1, 2, 3, 4)); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("../../evil.txt")); z.write(byteArrayOf(9)); z.closeEntry()
        }
        val store = ProjectStore(java.io.File(dir, "projects"))
        val r = AlightImporter.importFile(store, alm)
        assertEquals(2, r.project.layers.size)
        assertEquals(2, r.report.media)
        val found = r.project.media.first { it.name == "photo.png" }
        assertFalse(found.missing); assertTrue(java.io.File(found.path).exists()); assertEquals(4L, java.io.File(found.path).length())
        assertTrue(found.path.startsWith(store.mediaDir(r.project.id).path))     // extracted inside the project, never outside
        assertTrue(r.project.media.first { it.name == "gone.png" }.missing)
        assertEquals(listOf("gone.png"), r.report.missingMedia)
        assertFalse(java.io.File(dir, "evil.txt").exists())
        // stored project loads back
        val loaded = store.load(r.project.id)!!
        assertEquals(2, loaded.layers.size); assertEquals("Pkg", loaded.name)
        assertEquals(1, store.list().size)
    }

    @Test fun plainXmlImportKeepsLayersWithMissingMedia() {
        val dir = tempDir()
        val f = java.io.File(dir, "scene.xml")
        f.writeText("""<scene title="X" width="100" height="100" fps="24"><shape id="1" startTime="0" endTime="1000" fillType="color"><fillColor value="#ff00ff00"/></shape></scene>""")
        val r = AlightImporter.importFile(ProjectStore(java.io.File(dir, "p")), f)
        assertEquals(1, r.project.layers.size); assertEquals(24, r.project.fps)
    }

    @Test(expected = ImportException::class) fun garbageIsRejected() {
        val dir = tempDir(); val f = java.io.File(dir, "bad.alm"); f.writeBytes(byteArrayOf(0, 1, 2, 3, 4))
        AlightImporter.importFile(ProjectStore(java.io.File(dir, "p")), f)
    }

    @Test fun storeSavesListsRenamesAndDeletes() {
        val store = ProjectStore(java.io.File(tempDir(), "p"))
        val p = store.create("One", 1080, 1920, 30)
        assertEquals(1, store.list().size)
        store.rename(p.id, "Two"); assertEquals("Two", store.load(p.id)!!.name)
        store.delete(p.id); assertTrue(store.list().isEmpty())
    }
}

private fun loadEffects() = EffectsLibrary.load(
    java.io.File("src/main/assets/effects").listFiles()!!.filter { it.extension == "xml" }.associate { it.name to it.readText() })

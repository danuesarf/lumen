package app.lumen.photo

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Streams phone sensors to the page.
 *  - "light":       ambient light sensor, lux (incident light meter)
 *  - "orientation": rotation vector -> azimuth / pitch / roll in degrees (level + compass)
 *  - "raw:<index>": any sensor from list(), raw values (diagnostics)
 * Listeners are dropped on pause and restored on resume.
 */
class SensorHub(context: Context, private val emit: (key: String, values: JSONArray, accuracy: Int) -> Unit) {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val all: List<Sensor> = sm.getSensorList(Sensor.TYPE_ALL)
    private val active = HashMap<String, SensorEventListener>()
    private val wanted = LinkedHashSet<String>()
    private val last = HashMap<String, Long>()

    fun has(key: String) = sensorFor(key) != null

    fun list(): String {
        val arr = JSONArray()
        all.forEachIndexed { i, s ->
            arr.put(JSONObject().apply {
                put("index", i); put("name", s.name); put("vendor", s.vendor); put("type", s.type)
                put("stringType", s.stringType ?: ""); put("maxRange", s.maximumRange.toDouble())
                put("resolution", s.resolution.toDouble()); put("power", s.power.toDouble())
                put("wakeUp", s.isWakeUpSensor)
            })
        }
        return JSONObject().apply {
            put("sensors", arr)
            put("light", has("light")); put("orientation", has("orientation"))
        }.toString()
    }

    private fun sensorFor(key: String): Sensor? = when {
        key == "light" -> sm.getDefaultSensor(Sensor.TYPE_LIGHT)
        key == "orientation" -> sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        key.startsWith("raw:") -> key.removePrefix("raw:").toIntOrNull()?.let { all.getOrNull(it) }
        else -> null
    }

    fun start(key: String): Boolean {
        val s = sensorFor(key) ?: return false
        wanted += key
        if (active.containsKey(key)) return true
        val minGap = when (key) { "orientation" -> 50L; "light" -> 150L; else -> 200L }
        val l = object : SensorEventListener {
            private val rot = FloatArray(9); private val ori = FloatArray(3); private val cam = FloatArray(9); private val ori2 = FloatArray(3)
            override fun onSensorChanged(e: SensorEvent) {
                val now = System.currentTimeMillis()
                if (now - (last[key] ?: 0L) < minGap) return
                last[key] = now
                val out = JSONArray()
                if (key == "orientation") {
                    SensorManager.getRotationMatrixFromVector(rot, e.values)
                    SensorManager.getOrientation(rot, ori)
                    // azimuth (0 = north), pitch, roll in degrees
                    for (v in ori) out.put(Math.toDegrees(v.toDouble()))                 // 0-2: azimuth, pitch, roll (phone flat)
                    out.put(if (e.sensor.type == Sensor.TYPE_ROTATION_VECTOR) 1 else 0) // 3: 1 = magnetic north available
                    out.put(rot[6].toDouble()); out.put(rot[7].toDouble()); out.put(rot[8].toDouble()) // 4-6: world "up" in phone axes
                    SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_X, SensorManager.AXIS_Z, cam)
                    SensorManager.getOrientation(cam, ori2)
                    out.put(Math.toDegrees(ori2[0].toDouble()))                         // 7: heading the rear camera faces (phone upright)
                } else {
                    for (v in e.values) out.put(v.toDouble())
                }
                emit(key, out, e.accuracy)
            }
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }
        sm.registerListener(l, s, SensorManager.SENSOR_DELAY_UI)
        active[key] = l
        return true
    }

    fun stop(key: String) {
        wanted -= key
        active.remove(key)?.let { sm.unregisterListener(it) }
    }

    fun pause() { active.values.forEach { sm.unregisterListener(it) }; active.clear() }
    fun resume() { wanted.toList().forEach { start(it) } }
}

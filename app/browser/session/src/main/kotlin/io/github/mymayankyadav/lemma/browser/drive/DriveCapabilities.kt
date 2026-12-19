package io.github.mymayankyadav.lemma.browser.drive

import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** A successful report proves device support. The authenticated setting separately enables tasks. */
internal class DriveCapabilities(private val report: (JSONObject) -> JSONObject) {
    private var acknowledged: Pair<UUID, List<String>>? = null
    @Volatile private var enabled = false
    fun allowsTask(): Boolean = enabled

    @Synchronized fun clear() {
        acknowledged = null
        enabled = false
    }

    @Synchronized fun refresh(device: UUID, capabilities: List<String> = supported, force: Boolean = false): Boolean {
        val offered = device to capabilities.distinct().sorted()
        if (acknowledged == offered && !force) return enabled
        clear()
        require(offered.second.all { it in supported })
        val reply = report(JSONObject().put("device_id", device.toString())
            .put("request_id", UUID.randomUUID().toString()).put("reported_at", Instant.ofEpochMilli(System.currentTimeMillis()).toString())
            .put("capabilities", JSONArray(offered.second)))
        acknowledged = offered
        enabled = offered.second.containsAll(supported) && reply.opt("driveTasks") == true
        return enabled
    }

    companion object { val supported = listOf("tab_profiles_v1", "drive_task_v1") }
}

/** Worker thread only. Returns the authenticated value, never text from the page or chat. */
internal fun interface DriveTaskChannel {
    fun invoke(op: String, task: String?, args: JSONObject): Any?
    fun classifySave(task: String, args: JSONObject, current: () -> Boolean): Boolean = false
}

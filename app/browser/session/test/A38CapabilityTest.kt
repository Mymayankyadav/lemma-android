package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.browser.drive.DriveCapabilities
import io.github.mymayankyadav.lemma.gateway.CommandGateway.Kind
import java.util.UUID
import org.json.JSONObject

object A38CapabilityTest {
    @JvmStatic fun main(args: Array<String>) {
        val requests = mutableListOf<JSONObject>()
        val setting = JSONObject()
        val capabilities = DriveCapabilities { requests.add(it); setting }
        val device = UUID.randomUUID()
        check(!capabilities.allowsTask() && !capabilities.refresh(device))
        check(!capabilities.allowsTabProfiles())
        val command = DriveCommandFixture(JSONObject())
        val taskArgs = JSONObject().put("task_ref", "task-1234").put("generation", 1)
        check(command.execute(Kind.ACT, taskArgs).status() == "refused" && command.actions == 0)
        setting.put("driveTasks", true)
        check(!capabilities.refresh(device, listOf("tab_profiles_v1")))
        check(capabilities.allowsTabProfiles() && !capabilities.allowsTask())
        check(capabilities.refresh(device) && capabilities.refresh(device))
        check(requests.size == 3 && requests.map { it.getString("request_id") }.toSet().size == 3)
        check(requests.last().getString("device_id") == device.toString() &&
            requests.last().getJSONArray("capabilities").length() == 2)
        args.firstOrNull()?.let { java.io.File(it, "capabilities.json").writeText(requests.last().toString()) }
        setting.put("driveTasks", false)
        check(!capabilities.refresh(device, force = true))
        check(capabilities.allowsTabProfiles() && !capabilities.allowsTask())
        check(!capabilities.refresh(device, listOf("drive_task_v1")) && !capabilities.allowsTabProfiles())
        setting.put("driveTasks", "true")
        check(!capabilities.refresh(device, force = true))
        check(!capabilities.allowsTabProfiles())
        capabilities.clear()
        check(!capabilities.allowsTask() && !capabilities.allowsTabProfiles())
        println("A38_CAPABILITY_PASS")
    }
}

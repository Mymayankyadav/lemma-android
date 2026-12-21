package io.github.mymayankyadav.lemma.browser.drive.workflow

import org.json.JSONObject

internal fun Cursor.matchesCheckpoint(snap: JSONObject, program: WorkflowProgram, binding: WorkflowBinding): Boolean =
    snap.text("state") == status && snap.text("node_id") == program.ops[checkNotNull(pc)].text("node_id") &&
        snap.number("steps") == wire.getJSONObject("spent").number("steps") &&
        snap.getJSONArray("loop_path").toString() == jsonArray(frames.map { it.number("pass") }).toString() &&
        snap.text("value_ref") == (wire.value("checkpoint_ref") ?: binding.inputRef)

/** A version jump is permitted only across complete owner Pause/Resume pairs. */
internal fun Cursor.afterOwnerControls(
    receipt: JSONObject, program: WorkflowProgram, binding: WorkflowBinding,
): Cursor? = runCatching {
    val previous = stamp
    require(receipt.text("run_id") == previous.run && receipt.number("generation") == binding.generation)
    require(receipt.number("epoch") == previous.epoch && receipt.number("from_version") == previous.version)
    require(matchesCheckpoint(receipt.getJSONObject("checkpoint"), program, binding))
    require(fingerprint(wire.getJSONObject("inputs").toString().toByteArray()) == binding.inputDigest)
    val controls = receipt.rows("controls")
    require(controls.isNotEmpty() && controls.size % 2 == 0)
    require(receipt.number("version") == previous.version + controls.size)
    controls.forEachIndexed { index, entry ->
        require(entry.number("epoch") == previous.epoch && entry.number("version") == previous.version + index + 1)
        require(entry.text("kind") == if (index % 2 == 0) "owner_pause" else "owner_resume")
    }
    Cursor(wire.copyObject().put("version", previous.version + controls.size))
}.getOrNull()

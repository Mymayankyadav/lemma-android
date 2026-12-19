#!/usr/bin/env bash
# A38 host-only regression. Compile actual installed methods against deterministic
# window callbacks so a source change in the seat or the Kit changes the result.
set -euo pipefail
kit=$(cd "${1:?Supply the prepared Kit}" && pwd)
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../src"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
{
    sed -n '/^enum class DriveMode /,/^    if (!trustedPrompt/p' "$kit/agent/DriveStep.kt"
    sed -n '/^class DriveLifecycle(/,$p' "$kit/agent/DriveGeckoView.kt"
    echo 'object InstalledDriveRuntime { private fun mainThread() {}'
    sed -n '/^    fun bindOwnerLifecycle(/,/^    }$/p' "$src/kit/kotlin/org/lemma/browser/core/InstalledDriveRuntime.kt"
    echo '}'
    echo 'class Host(private val seat: GeckoDriveSeat, private val driveTask: Task?, private val closed: Boolean) {'
    echo '    private val engine = Any()'
    echo '    private var driving = false'
    sed -n '/^    internal fun observeState(/,/^        }$/p' \
        "$src/main/kotlin/io/github/mymayankyadav/lemma/browser/session/GeckoKitSeat.kt"
    echo '}'
} > "$work/Installed.kt"
kotlinc -jvm-target 17 -d "$work/classes" "$work/Installed.kt" "$here/A38PromptLifecycleTest.kt"
kotlin -cp "$work/classes" A38PromptLifecycleTestKt

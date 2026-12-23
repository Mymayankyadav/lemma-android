# Source this file. It reads declarations of the Kit that share a file with Android Views; $1 is the Kit's Drive companion folder.

# The companion host without its workflow surfaces, which run-journey-tests.sh compiles.
kit_companion_host() {
    sed -e '/^import android\./d' -e '/^import org\.lemma\.browser\.\(agent\|approvals\|core\)\./d' \
        -e '/^    internal var workflows/,$c }' "$1/DriveTaskCompanionHost.kt"
}

# The immutable values that DriveEvents, DecisionBinding and the task snapshot use, one file each in $2.
# The Kit co-locates them with Android Views and Uri-only operations.
kit_drive_values() {
    { head -2 "$1/DriveTaskHost.kt"; grep -E '^data class .*Ref\(|^enum class DecisionOutcome' "$1/DriveTaskHost.kt"; } > "$2/Refs.kt"
    { head -2 "$1/DriveTaskFiles.kt"; grep '^import java.time.Instant' "$1/DriveTaskFiles.kt"
      sed -n '/^enum class FileAccess/,/^}$/p; /^data class StagedFile(/,/^)/p' "$1/DriveTaskFiles.kt"; } > "$2/Files.kt"
    { head -2 "$1/ResearchReportCard.kt"; sed -n '/^data class ResearchReport(/,/^}$/p' "$1/ResearchReportCard.kt"; } > "$2/Report.kt"
    { head -2 "$1/../CompanionHeader.kt"; sed -n '/^sealed interface DriveTaskHeaderState/,/^}$/p' "$1/../CompanionHeader.kt"; } > "$2/Header.kt"
    kit_companion_host "$1" | sed -n '1,/^)/p' > "$2/Snapshot.kt"
}

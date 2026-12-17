"""Compile the candidate seat methods with B52's JVM model. Never modify the input checkout."""
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
BLOCKS = {
    "state": ("    private lateinit var runner", "    private val lifecycle"),
    "init": ("        runner = ClassifiedStepRunner", "        if (taskTabsEnabled) configure"),
    "commands": ("    /** Existing callers retain", "    /** A classified review"),
    "deliver": ("    private fun <T> CompletionStage<T>.deliver", "    fun tabBadges"),
    "display": ("    private fun display(state: DriveState)", "        if (state.mode == DriveMode.STOPPED) approvedFiles"),
}


def extract(source, start, end):
    i = source.index(start)
    return source[i:source.index(end, i)].rstrip()


def check(kit, gradle, tmp):
    def run(*args):
        subprocess.run(args, cwd=tmp, check=True)

    # Copy only the touched seat. The model uses the original Kit policy, as the
    # Android installation's rule evaluator requires the device application.
    seat = Path("approvals-ui/GeckoDriveSeat.kt")
    (tmp / seat).parent.mkdir()
    (tmp / seat).write_bytes((kit / seat).read_bytes())
    run("git", "apply", "--whitespace=error", HERE.parent.parent / "kit-classified-seat.patch")
    source = (tmp / seat).read_text()
    probe = (HERE / "Probe.kt.in").read_text()
    for key, bounds in BLOCKS.items():
        probe = probe.replace("@" + key + "@", extract(source, *bounds))
    (tmp / "Probe.kt").write_text(probe)
    payment = (kit / "agent/payment/DrivePaymentBoundary.kt").read_text()
    wrapper = extract(payment, "internal fun paymentBrowser", "/** UI-thread boundary")
    (tmp / "Boundary.kt").write_text((HERE / "Boundary.kt.in").read_text() + wrapper + "\n")
    files = (HERE / "sources.txt").read_text().splitlines()
    policy = "agent/DriveRulePolicy.kt"
    (tmp / "DriveRulePolicy.kt").write_bytes(subprocess.check_output(
        ["git", "show", "HEAD:" + policy], cwd=kit))
    lib = gradle / "lib"
    stdlib = lib / "kotlin-stdlib-2.0.21.jar"
    run("java", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-cp", str(lib / "*"),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect", "-no-stdlib",
        "-jvm-target", "17", "-classpath", stdlib, "-d", "test.jar",
        "DriveRulePolicy.kt", "Boundary.kt", "Probe.kt", *(kit / f for f in files if f != policy))
    cp = f"{stdlib}:test.jar:{kit}/rules/src/main/resources"
    fixture = Path("tests/profiles/tab_open_examples.json")
    (tmp / fixture).parent.mkdir(parents=True)
    (tmp / fixture).write_bytes((kit / fixture).read_bytes())
    for suite in ("B50DriveTabsTest", "B52PersonalTabsTest"):
        run("java", "-cp", cp, "org.lemma.browser.agent.tabs." + suite)
    for mode in ("retire", "mixed", "prefix"):
        run("java", "-cp", cp, "org.lemma.browser.agent.classify.ProbeKt", mode)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: check.py PREPARED_B52_CHECKOUT GRADLE_8_13_HOME")
    with tempfile.TemporaryDirectory() as work:
        check(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), Path(work))

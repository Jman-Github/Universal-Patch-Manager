"""Run runtime naming and offline update policy regressions before assembleRelease."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[4]
JAVA = Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-17")) / "bin/java.exe"
caches = [ROOT / ".gradle-user-home/caches/modules-2/files-2.1",
          Path(os.environ.get("GRADLE_RO_DEP_CACHE", r"E:\Android\caches")) / "modules-2/files-2.1"]

def artifact(group, name, version="*"):
    found = [p for cache in caches for p in (cache / group / name).glob(version + "/*/*.jar")]
    if not found:
        raise RuntimeError(f"Missing cached {group}:{name}:{version}")
    return max(found, key=lambda p: tuple(map(int, re.findall(r"\d+", p.parent.parent.name))))

def cp(paths):
    return os.pathsep.join(map(str, paths))

kotlin = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]["kotlin"]
compiler = [artifact("org.jetbrains.kotlin", name, kotlin) for name in
            ("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-reflect", "kotlin-script-runtime")]
compiler += [artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm"), artifact("org.jetbrains", "annotations")]
deps = [artifact("org.jetbrains.kotlin", "kotlin-stdlib", kotlin),
        artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
        artifact("junit", "junit", "4.13.2"), artifact("org.hamcrest", "hamcrest-core"),
        artifact("org.jetbrains", "annotations")]
base = "app/universal/patch/manager/"
sources = [ROOT / ("app/src/main/java/" + base + path) for path in (
    "network/runtime/LoadedPatcherRuntimePlugin.kt", "network/runtime/PatcherRuntimeKind.kt",
    "patcher/patch/PatchBundleType.kt", "domain/repository/BundleUpdateNetworkPolicy.kt",
    "domain/bundles/LegacyDiscoveryMigration.kt", "network/api/ExternalBundlesEndpoints.kt",
    "ui/viewmodel/ManagerUpdateChannel.kt", "util/ScrollDirectionTracker.kt")]
sources += [ROOT / ("app/src/test/java/" + base + path) for path in (
    "network/runtime/LoadedPatcherRuntimePluginTest.kt", "domain/repository/BundleUpdateNetworkPolicyTest.kt",
    "ui/viewmodel/ManagerUpdateChannelTest.kt", "util/ScrollDirectionTrackerTest.kt")]
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="bundle-ui-issues-", dir=ROOT / "build") as work:
    # Use the production badge's equality without compiling its Android repository.
    repository = (ROOT / "app/src/main/java" / base / "domain/repository/PatchBundleRepository.kt").read_text(encoding="utf-8")
    badge = next(block for block in repository.split("\n\n") if "class ManualBundleUpdateInfo(" in block)
    fixture = Path(work) / "PatchBundleRepository.kt"
    fixture.write_text(
        "package app.universal.patch.manager.domain.repository\nclass PatchBundleRepository {\n" + badge + "\n}\n",
        encoding="utf-8",
    )
    sources.append(fixture)
    classes = Path(work) / "classes"
    subprocess.run(list(map(str, [JAVA, "-cp", cp(compiler),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
        "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, *sources])),
        check=True, timeout=90)
    subprocess.run(list(map(str, [JAVA, "-cp", cp([classes] + deps), "org.junit.runner.JUnitCore",
        "app.universal.patch.manager.network.runtime.LoadedPatcherRuntimePluginTest",
        "app.universal.patch.manager.domain.repository.BundleUpdateNetworkPolicyTest",
        "app.universal.patch.manager.ui.viewmodel.ManagerUpdateChannelTest",
        "app.universal.patch.manager.util.ScrollDirectionTrackerTest"])),
        check=True, timeout=90)

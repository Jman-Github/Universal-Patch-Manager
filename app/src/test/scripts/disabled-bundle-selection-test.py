"""Exercise production selection filtering across bundle disable/re-enable transitions."""
from pathlib import Path
import subprocess,tempfile,os
root=Path(__file__).resolve().parents[4]
helper=root/'app/src/test/scripts/bundle-ui-issues-test.py'
env={'__file__':str(helper)}
exec(helper.read_text(encoding='utf-8').split('(ROOT / "build").mkdir',1)[0],env)
text=(root/'app/src/main/java/app/universal/patch/manager/ui/viewmodel/SelectedAppInfoViewModel.kt').read_text(encoding='utf-8')
method=text.split('    private fun pruneSelectionForAvailability(',1)[1].split('    val requiredVersion',1)[0]
method='    private fun pruneSelectionForAvailability('+method
restore=text[text.index('    private fun restorePendingOptions('):text.index('    private fun loadOptionsFromRepository(')]
rename=text.split('            deferredRenameSelection = ',1)[1].split(',\n',1)[0]
scope=text[text.index('internal fun SelectionState.forCurrentBuild('):text.index('internal sealed interface SelectionState')]
custom_start=text.index('    data class Customized(')
custom=text[custom_start:text.index('        override fun patches(',custom_start)]
bundle=(root/'app/src/main/java/app/universal/patch/manager/patcher/patch/PatchBundleInfo.kt').read_text(encoding='utf-8')
start=bundle.index('internal fun PatchSelection.forEditedBuilds(')
builds=bundle[start:bundle.index('\n}',start)+2]
fixture="""
typealias PatchInstallerType = Int
typealias PatchSelection = Map<Int,Set<String>>
data class Patch(val name: String)
object PatchBundleInfo {
    data class Scoped(val uid: Int, val patches: List<Patch>,
        val storedPatchIndex: Map<String, Patch> = patches.associateBy(Patch::name),
        val ambiguousMorpheNames: Set<String> = emptySet(), val otherBuildPatches: Set<String> = emptySet(),
        val formFactor: String? = null) {
        fun patchSequence(allow: Boolean) = patches.asSequence()
    }
}
sealed interface SelectionState {
    data object Default : SelectionState
""" + custom + """
        fun patches(bundles:List<PatchBundleInfo.Scoped>,vararg args:Any?) =
            bundles.associate { bundle -> bundle.uid to patchSelection[bundle.uid].orEmpty()
                .mapNotNullTo(mutableSetOf()) { bundle.storedPatchIndex[it]?.name?.takeUnless { key -> key == "locked" } } }
    }
}
""" + builds + "\n" + scope + """
class Flow<T>(var value:T)
class Options(val colors: Map<String, String> = emptyMap()) {
    fun mergePickerEdits(edits:Options,bundles:List<PatchBundleInfo.Scoped>) = this
}
class Saved(val bundleUid: Int, val options: Map<String, String>)
class Rows(val bundles: List<Saved>) {
    fun restoreVisibleOptions(scoped: Map<Int,PatchBundleInfo.Scoped>): Restored {
        val row = bundles.single()
        val visible = scoped[row.bundleUid]?.storedPatchIndex.orEmpty()
        val colors = row.options.mapNotNull { (name, value) -> visible[name]?.name?.let { it to value } }.toMap()
        return Restored(Options(colors), if (colors.isEmpty()) this else null)
    }
}
class Restored(val options: Options, val pendingOptions: Rows?) {
    fun applyRestoredOptionsTo(previous: Options) = Options(options.colors + previous.colors)
}
class Fixture(selection: Map<Int,Set<String>>) {
    var selectionState: SelectionState = SelectionState.Customized(selection)
    var editedBuilds = emptyMap<Int, Set<String>>()
    private fun List<PatchBundleInfo.Scoped>.selectsPackageRename(ids: Map<Int, Set<String>>) =
        any { "rename" in ids[it.uid].orEmpty() }
    fun deferRename(bundles: List<PatchBundleInfo.Scoped>, persistConfiguration: Boolean = true): Boolean {
        val active = selectionState.forCurrentBuild(bundles, editedBuilds)
        val selection = (active as? SelectionState.Customized)?.patches(bundles) ?: mapOf(1 to setOf("rename"))
        return """ + rename + """
    }
    val preferredBundleUidFlow=Flow<Int?>(null)
    val preferredBundleOverrideFlow=Flow<String?>(null)
    val usingMountInstall=false
    val patchAvailabilityEnabled=true
    var options=Options()
    var uneditedOptions: Rows? = null
    var pendingMorpheOptions: Rows? = null
    fun replaceOptions(options:Options) { this.options = options }
""" + restore + """
    fun installerTypeFor(mount:Boolean)=0
    fun shouldRemoveGmsCore(mount:Boolean)=false
    fun apply(bundles:List<PatchBundleInfo.Scoped>)=pruneSelectionForAvailability(bundles,false)
""" + method + """
}
fun main() {
    val a=setOf("a1","a2","a3")
    val b=setOf("b1","b2")
    val bundleA=PatchBundleInfo.Scoped(1,a.map(::Patch))
    val bundleB=PatchBundleInfo.Scoped(2,b.map(::Patch))
    val locked = listOf(bundleA.copy(patches=listOf(Patch("locked")),
        storedPatchIndex=mapOf("locked" to Patch("locked"))), bundleB)
    fun lockedChoice() = Fixture(mapOf(1 to setOf("locked")))
    val preferred = lockedChoice()
    preferred.preferredBundleUidFlow.value = 1
    preferred.apply(locked)
    check(preferred.selectionState is SelectionState.Customized)
    preferred.preferredBundleUidFlow.value = null
    preferred.preferredBundleOverrideFlow.value = "1.2"
    preferred.apply(locked)
    check(preferred.selectionState is SelectionState.Customized)
    preferred.preferredBundleOverrideFlow.value = " "
    preferred.apply(locked)
    check(preferred.selectionState == SelectionState.Default)
    val ambiguous = Fixture(mapOf(1 to setOf("locked", "Alias")))
    ambiguous.apply(listOf(locked.first().copy(ambiguousMorpheNames=setOf("Alias")), bundleB))
    check(ambiguous.selectionState is SelectionState.Customized)
    println("PASS: unavailable choices use defaults only in automatic mode without waiting aliases")
    val unavailable=Fixture(emptyMap())
    unavailable.selectionState=SelectionState.Customized(emptyMap(), fromRecord=true)
    unavailable.apply(listOf(bundleA))
    check(unavailable.selectionState is SelectionState.Customized) { "A missing source selected unrelated defaults" }
    unavailable.selectionState=SelectionState.Customized(mapOf(1 to setOf("removed")), fromRecord=true)
    repeat(2) { unavailable.apply(listOf(bundleA)) }
    check((unavailable.selectionState as SelectionState.Customized).patchSelection.isEmpty())
    val recommended = Fixture(emptyMap())
    recommended.selectionState = SelectionState.Customized(emptyMap(), unsavedRecommendation = true, recommendationBundleUid = 1)
    recommended.apply(listOf(bundleA, bundleB))
    check((recommended.selectionState as SelectionState.Customized).recommendationBundleUid == 1) {
        "Clearing the version override during APK attachment lost the recommended bundle"
    }
    recommended.apply(listOf(PatchBundleInfo.Scoped(1,emptyList(),formFactor="WEARABLE"), bundleB))
    check(recommended.selectionState is SelectionState.Default) {
        "An unavailable implicit recommendation blocked the compatible bundle"
    }
    val missingRecommendation = Fixture(emptyMap())
    missingRecommendation.selectionState = SelectionState.Customized(emptyMap(), unsavedRecommendation = true, recommendationBundleUid = 1)
    missingRecommendation.apply(listOf(bundleB))
    check(missingRecommendation.selectionState is SelectionState.Default)
    val ordinary=Fixture(mapOf(1 to setOf("removed")))
    ordinary.apply(listOf(bundleA))
    check(ordinary.selectionState is SelectionState.Default)
    val model=Fixture(mapOf(1 to a,2 to b))
    model.apply(listOf(bundleA))
    check((model.selectionState as SelectionState.Customized).patchSelection == mapOf(1 to a,2 to b))
    model.apply(listOf(bundleA,bundleB))
    check((model.selectionState as SelectionState.Customized).patchSelection.values.sumOf {it.size}==5)
    val inactiveOnly=Fixture(mapOf(2 to b))
    inactiveOnly.apply(listOf(bundleA))
    check(inactiveOnly.selectionState is SelectionState.Customized)
    inactiveOnly.apply(listOf(bundleB))
    check((inactiveOnly.selectionState as SelectionState.Customized).patchSelection[2]==b)
    val pending=Fixture(mapOf(1 to setOf("old-phone")))
    pending.apply(listOf(bundleA.copy(otherBuildPatches=setOf("old-phone"))))
    check((pending.selectionState as SelectionState.Customized).patchSelection[1]==setOf("old-phone"))
    val phone = bundleA.copy(storedPatchIndex=bundleA.storedPatchIndex+("old-phone" to Patch("a1")))
    pending.apply(listOf(phone))
    check((pending.selectionState as SelectionState.Customized).patches(listOf(phone))[1]==setOf("a1"))
    val legacy = Fixture(mapOf(1 to setOf("Ads")))
    legacy.uneditedOptions = Rows(listOf(Saved(1, mapOf("Ads" to "blue"))))
    for (id in listOf("MOBILE", "TV", "MOBILE")) {
        val patch = Patch(id)
        val other = if (id == "TV") "MOBILE" else "TV"
        val scope = listOf(PatchBundleInfo.Scoped(1, listOf(patch), mapOf(id to patch, "Ads" to patch),
            otherBuildPatches = setOf(other)))
        legacy.apply(scope)
        val current = legacy.selectionState as SelectionState.Customized
        check(current.patchSelection[1] == setOf("Ads"))
        check(current.patches(scope)[1] == setOf(id))
        check(legacy.options.colors == mapOf(id to "blue"))
        check(legacy.pendingMorpheOptions == null)
    }
    val rename = Patch("rename")
    val renameScope = listOf(PatchBundleInfo.Scoped(1, listOf(rename), mapOf("former-id" to rename, "rename" to rename)))
    val savedRename = Fixture(mapOf(1 to setOf("former-id")))
    check(savedRename.deferRename(renameScope))
    check(!savedRename.deferRename(renameScope, persistConfiguration = false))
    check(!legacy.deferRename(renameScope))
    val tvDefaults = listOf(renameScope.single().copy(formFactor = "TV", otherBuildPatches = setOf("phone-only")))
    savedRename.selectionState = SelectionState.Customized(mapOf(1 to setOf("phone-only")))
    savedRename.editedBuilds = mapOf(1 to setOf("TV"))
    check(savedRename.selectionState.forCurrentBuild(tvDefaults, savedRename.editedBuilds) == SelectionState.Default)
    check(!savedRename.deferRename(tvDefaults)) { "Default rename would overwrite the output package's custom choices" }
    savedRename.selectionState = SelectionState.Default
    check(!savedRename.deferRename(renameScope))
    val explicit = Fixture(mapOf(1 to setOf("MOBILE")))
    val tv = listOf(PatchBundleInfo.Scoped(1, listOf(Patch("TV")), otherBuildPatches = setOf("MOBILE")))
    explicit.apply(tv)
    val wrong = explicit.selectionState as SelectionState.Customized
    check(wrong.patchSelection[1] == setOf("MOBILE") && wrong.patches(tv)[1].isNullOrEmpty())
    model.apply(emptyList())
    check(model.selectionState is SelectionState.Customized)
    println("PASS: legacy selection and options follow APK changes; inactive selections survive disable/re-enable, including inactive-only and empty bundle lists")
}
"""
(root/'build').mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(dir=root/'build',prefix='disabled-selection-') as tmp:
    work=Path(tmp); source=work/'Test.kt';source.write_text(fixture,encoding='utf-8')
    classes=work/'classes'
    cp=env['cp'];deps=env['deps']
    subprocess.run(list(map(str,[env['JAVA'],'-cp',cp(env['compiler']),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp(deps),'-d',classes,source])),check=True)
    for flags in ([], ['-ea']):
        subprocess.run(list(map(str,[env['JAVA'],*flags,'-cp',cp([classes]+deps),'TestKt'])),check=True)

package app.universal.patch.manager.patcher.runtime.morphe

private const val OWNER = "app.morphe.patcher.extensions.InstructionExtensions"
private const val RECEIVER = "app.morphe.patcher.util.proxy.mutableTypes.MutableMethod"
private const val LABEL = "app.morphe.patcher.util.smali.ExternalLabel"
private const val JVM_SIGNATURE = "void $OWNER.addInstructions($RECEIVER, int, java.lang.String, $LABEL[])"
private const val ART_SIGNATURE = "addInstructions(L$RECEIVER;ILjava.lang.String;[L$LABEL;)V in class L$OWNER;"

internal fun requiresMorpheExternalLabelsUpdate(trace: String): Boolean =
    trace.lineSequence().any { line ->
        val detail = line.substringAfter("NoSuchMethodError:", "").trimStart()
        // Match the specific overload added in 2.8.0, using the two VMs' error formats.
        detail == "'$JVM_SIGNATURE'" || ART_SIGNATURE in detail.replace('/', '.')
    }

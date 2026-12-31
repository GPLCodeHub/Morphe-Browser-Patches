package app.morphe.patches.brave

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatch
import app.morphe.patcher.patch.ResourcePatch
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

internal const val MORPHE_SETTINGS_PATCH_NAME = "Morphe Patches Settings"
internal const val MORPHE_SETTINGS_CLASS = "Lapp/morphe/extension/brave/MorpheSettings;"
internal const val MORPHE_PREFS_CLASS = "Lapp/morphe/extension/brave/MorphePrefs;"
internal const val BRAVE_MAIN_PREFS_CLASS =
    "Lorg/chromium/chrome/browser/settings/BraveMainPreferencesBase;"
internal const val MORPHE_MARKERS_ASSET_DIR = "assets/morphe_patches"

/** Writes an empty marker file under `assets/morphe_patches/<patchId>` with zero cross-patch conflict. */
internal fun ResourcePatchContext.writeMorphePatchMarker(patchId: String) {
    val marker = get("$MORPHE_MARKERS_ASSET_DIR/$patchId")
    marker.parentFile?.mkdirs()
    marker.writeText("1")
}

private val braveMorpheSettingsResourcePatch: ResourcePatch = resourcePatch(
    name = "$MORPHE_SETTINGS_PATCH_NAME resources",
    description = "Prepares the Morphe Patches marker directory inside Brave assets.",
    default = true,
) {
    compatibleWith(*braveCompatibilities(stableExperimental = false, betaNightlyExperimental = false).toTypedArray())
    execute {
        val dir = get(MORPHE_MARKERS_ASSET_DIR)
        dir.mkdirs()
    }
}

@Suppress("unused")
val braveMorpheSettingsPatch: BytecodePatch = bytecodePatch(
    name = MORPHE_SETTINGS_PATCH_NAME,
    description = "Adds a native-styled \"Morphe Patches\" section at the very top of Brave's " +
        "Settings page with live toggles for installed patches and their features. " +
        "Matches Brave light, dark, and AMOLED themes.",
    default = true,
) {
    dependsOn(braveMorpheSettingsResourcePatch)
    extendWith("extensions/extension.mpe")
    compatibleWith(*braveCompatibilities(stableExperimental = false, betaNightlyExperimental = false).toTypedArray())

    execute {
        val targetClass = mutableClassDefBy(BRAVE_MAIN_PREFS_CLASS)
        val onResume = targetClass.methods.firstOrNull {
            it.name == "onResume" &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "V" &&
                it.implementation != null
        } ?: error("Unable to locate onResume()V in $BRAVE_MAIN_PREFS_CLASS")

        val instructions = onResume.implementation!!.instructions.toList()
        val superIdx = instructions.indexOfFirst { insn ->
            (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onResume"
        }
        val insertAt = if (superIdx >= 0) superIdx + 1 else 0
        onResume.addInstructions(
            insertAt,
            "invoke-static/range {p0 .. p0}, $MORPHE_SETTINGS_CLASS->attachToSettings(Ljava/lang/Object;)V",
        )
        println("[Morphe Settings] Hooked $BRAVE_MAIN_PREFS_CLASS->onResume()V@$insertAt")
    }
}

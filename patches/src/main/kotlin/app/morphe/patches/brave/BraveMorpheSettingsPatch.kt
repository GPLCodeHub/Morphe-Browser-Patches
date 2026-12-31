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
internal const val BRAVE_MAIN_SETTINGS_CLASS =
    "Lorg/chromium/chrome/browser/settings/MainSettings;"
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
        val classesByType = mutableMapOf<String, com.android.tools.smali.dexlib2.iface.ClassDef>()
        classDefForEach { classesByType[it.type] = it }

        fun findOnResumeInHierarchy(startType: String): com.android.tools.smali.dexlib2.iface.ClassDef? {
            val visited = mutableSetOf<String>()
            var cursor: String? = startType
            while (cursor != null &&
                !cursor.startsWith("Landroid/") &&
                !cursor.startsWith("Landroidx/") &&
                visited.add(cursor)
            ) {
                val cls = classesByType[cursor] ?: break
                val match = cls.methods.firstOrNull {
                    it.name == "onResume" &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == "V" &&
                        it.implementation != null &&
                        !com.android.tools.smali.dexlib2.AccessFlags.ABSTRACT.isSet(it.accessFlags)
                }
                if (match != null) return cls
                cursor = cls.superclass
            }
            return null
        }

        fun hookExistingOnResume(owner: com.android.tools.smali.dexlib2.iface.ClassDef): String {
            val onResume = mutableClassDefBy(owner).methods.first {
                it.name == "onResume" && it.parameterTypes.isEmpty() && it.returnType == "V"
            }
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
            return "${owner.type}->onResume()V@$insertAt"
        }

        // Strategy 1: Prefer concrete MainSettings subclass hierarchy, then BraveMainPreferencesBase.
        val startCandidates = listOf(BRAVE_MAIN_SETTINGS_CLASS, BRAVE_MAIN_PREFS_CLASS)
            .filter { it in classesByType }
        val existingOwner = startCandidates.firstNotNullOfOrNull(::findOnResumeInHierarchy)
        if (existingOwner != null) {
            val info = hookExistingOnResume(existingOwner)
            println("[Morphe Settings] Hooked existing $info")
            return@execute
        }

        // Strategy 2: R8 may have moved onResume()V into a direct subclass of BraveMainPreferencesBase.
        val subclassOwners = classesByType.values.filter { cls ->
            cls.superclass == BRAVE_MAIN_PREFS_CLASS &&
                cls.methods.any {
                    it.name == "onResume" &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == "V" &&
                        it.implementation != null &&
                        !com.android.tools.smali.dexlib2.AccessFlags.ABSTRACT.isSet(it.accessFlags)
                }
        }
        if (subclassOwners.isNotEmpty()) {
            val infos = subclassOwners.map(::hookExistingOnResume)
            println("[Morphe Settings] Hooked subclass ${infos.joinToString(", ")}")
            return@execute
        }

        // Strategy 3: Neither MainSettings nor BraveMainPreferencesBase overrides onResume()V;
        // synthesize a lightweight override calling super.onResume() + MorpheSettings.attachToSettings(this).
        val targetType = startCandidates.firstOrNull()
            ?: error("Unable to locate MainSettings or BraveMainPreferencesBase in target Brave APK")
        val targetClass = mutableClassDefBy(targetType)
        val superType = targetClass.superclass
            ?: error("Target settings class $targetType has no superclass")
        val newMethod = app.morphe.patcher.util.proxy.mutableTypes.MutableMethod(
            com.android.tools.smali.dexlib2.immutable.ImmutableMethod(
                targetType,
                "onResume",
                emptyList(),
                "V",
                com.android.tools.smali.dexlib2.AccessFlags.PUBLIC.value,
                emptySet(),
                emptySet(),
                com.android.tools.smali.dexlib2.builder.MutableMethodImplementation(1),
            ),
        )
        newMethod.addInstructions(
            0,
            """
                invoke-super/range {p0 .. p0}, $superType->onResume()V
                invoke-static/range {p0 .. p0}, $MORPHE_SETTINGS_CLASS->attachToSettings(Ljava/lang/Object;)V
                return-void
            """.trimIndent(),
        )
        targetClass.methods.add(newMethod)
        println("[Morphe Settings] Synthesized $targetType->onResume()V (super=$superType)")
    }
}

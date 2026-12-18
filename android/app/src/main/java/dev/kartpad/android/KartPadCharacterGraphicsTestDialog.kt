package dev.kartpad.android

import android.app.AlertDialog
import android.content.Context

internal object KartPadCharacterGraphicsTestDialog {
    fun show(context: Context, openGpuDriver: (() -> Unit)? = null) {
        val modes = KartPadCharacterGraphicsTest.Mode.entries
        var selected = KartPadCharacterGraphicsTest.mode(context)
        val builder = AlertDialog.Builder(context)
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(selected)) { _, which ->
                selected = modes[which]
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val saved = KartPadCharacterGraphicsTest.setMode(context, selected)
                AlertDialog.Builder(context)
                    .setTitle(if (saved) "Restart Required" else "Setting Not Saved")
                    .setMessage(if (saved)
                        "Saved: ${selected.label}. Fully close KartPad and reopen it before checking the same character screen. These options are for characters that appear broken or stretched, mostly on Snapdragon phones. They are experimental and may run slower. If characters look wrong or the game misbehaves, choose Automatic." +
                            (if (KartPadNativeRuntime.engine(context.filesDir) == KartPadNativeRuntime.WIICOMPILED)
                                "\n\nYou're using the WiiCompiled 0.9 (Beta) graphics engine. It only uses the native uniform buffers part of these options; the rest apply to Classic." else "")
                    else "The previous setting is unchanged. Please try again.")
                    .setPositiveButton("OK", null).show()
            }
        if (openGpuDriver != null || KartPadNativeRuntime.isLikelyAdreno()) {
            builder.setCustomTitle(android.widget.TextView(context).apply {
                text = "Character Graphics Test\nCharacters invisible or faces only on Snapdragon? Try GPU Driver (Turnip) first — these tests don't fix Qualcomm's driver bug."
                textSize = 15f
                setPadding(48, 36, 48, 12)
            })
        } else {
            builder.setTitle("Character Graphics Test")
        }
        if (openGpuDriver != null) {
            builder.setNeutralButton("GPU Driver…") { _, _ -> openGpuDriver() }
        }
        builder.show()
    }
}

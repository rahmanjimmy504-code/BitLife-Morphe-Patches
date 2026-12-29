package app.bitlifemenu.patches.pairip

import app.bitlifemenu.patches.shared.Constants.COMPATIBILITY_BITLIFE
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch

/**
 * Bypass for Google PairIP's Java checks in BitLife 3.29.0.
 *
 * Morphe re-signs the APK. PairIP's [com.pairip.SignatureCheck] compares the signing
 * certificate with Google's and [com.pairip.licensecheck.LicenseClient] checks the Play
 * licence; when either fails BitLife shows the "get BitLife from Google Play"
 * LicenseActivity instead of the game.
 *
 * This patch returns early from both Java entry points, while leaving the rest of
 * PairIP (including the native VM, its string pools and its virtualised methods)
 * untouched so it can initialise the app normally.
 *
 * Kept deliberately minimal: the native VM is NOT disabled. Skipping its startup
 * program breaks Unity's native library loading on some re-signed builds.
 */
@Suppress("unused")
val pairipBypassPatch = bytecodePatch(
    name = "Bypass PairIP protection",
    description = "Bypasses PairIP's APK signature check and Play licence check that show " +
        "\"get BitLife from Google Play\" after Morphe re-signs the APK. The native PairIP " +
        "runtime is left intact. Specific to BitLife 3.29.0.",
    default = true
) {
    compatibleWith(COMPATIBILITY_BITLIFE)

    execute {
        // Do not throw SignatureTamperedException when the APK is signed with Morphe's key.
        Fingerprint(
            definingClass = "Lcom/pairip/SignatureCheck;",
            name = "verifyIntegrity",
            returnType = "V",
            parameters = listOf("Landroid/content/Context;")
        ).method.addInstructions(0, "return-void")

        // Do not bind Play's licensing service or start LicenseActivity / the paywall.
        Fingerprint(
            definingClass = "Lcom/pairip/licensecheck/LicenseClient;",
            name = "checkLicense",
            returnType = "V",
            parameters = listOf("Landroid/content/Context;")
        ).method.addInstructions(0, "return-void")

        // If the native runtime still starts the licence screen through another path,
        // dismiss it immediately instead of showing "get BitLife from Google Play".
        Fingerprint(
            definingClass = "Lcom/pairip/licensecheck/LicenseActivity;",
            name = "onStart",
            returnType = "V",
            parameters = emptyList()
        ).method.addInstructions(
            0,
            """
                invoke-virtual {p0}, Landroid/app/Activity;->finish()V
                return-void
            """.trimIndent()
        )

        // Belt-and-braces: stop every PairIP path that can open Play Store or its dialogs.
        // None of these methods is needed by the native VM or by Unity.
        fun noop(classType: String, name: String, returnType: String, parameters: List<String>) {
            Fingerprint(
                definingClass = classType,
                name = name,
                returnType = returnType,
                parameters = parameters
            ).method.addInstructions(0, "return-void")
        }

        val licenseClient = "Lcom/pairip/licensecheck/LicenseClient;"
        noop(licenseClient, "startPaywallActivity", "V", listOf("Landroid/app/PendingIntent;"))
        noop(licenseClient, "startErrorDialogActivity", "V", emptyList())
        noop(licenseClient, "startLicenseActivity", "V", listOf("Landroid/content/Intent;"))

        val licenseActivity = "Lcom/pairip/licensecheck/LicenseActivity;"
        noop(licenseActivity, "showPaywallAndCloseApp", "V", emptyList())
        noop(licenseActivity, "showErrorDialog", "V", emptyList())
        noop(licenseActivity, "closeApp", "V", emptyList())
        noop(licenseActivity, "exitApp", "V", emptyList())
    }
}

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
    }
}

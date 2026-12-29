package app.bitlifemenu.patches.pairip

import app.bitlifemenu.patches.shared.Constants.COMPATIBILITY_BITLIFE
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.encodedValue.MutableStringEncodedValue
import app.morphe.patcher.util.smali.toInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue

/**
 * Makes BitLife 3.29.0 survive Morphe re-signing.
 *
 * PairIP protects BitLife at three levels:
 *  - SignatureCheck.verifyIntegrity aborts startup when the certificate is not Google's.
 *  - LicenseClient.checkLicense binds Play's licensing service and, when it fails, launches
 *    LicenseActivity ("get BitLife from Google Play").
 *  - The native PairIP VM (libpairipcore.so) runs at startup, fills 32 String-pool classes,
 *    installs reflection Method holders and executes 20 virtualised SDK methods. The native VM's
 *    bytecode is tied to the Play signature: on a re-signed APK it SIGSEGVs in libpairipcore.so.
 *
 * This patch bypasses the two Java checks, stops the native VM before it runs, restores the real
 * runtime String values (recovered from a heap dump of the untouched Play-signed build), and
 * replaces the virtualised methods: the 10 reflection-backed framework/Unity lifecycle methods get
 * their original implementations (via the synthetic helpers PairIP left in the classes), while the
 * 20 VMRunner-backed void receivers become no-ops and the two WorkManager doWork methods succeed.
 */
@Suppress("unused")
val pairipBypassPatch = bytecodePatch(
    name = "Bypass PairIP protection",
    description = "Neutralises Google PairIP so BitLife stays playable after Morphe re-signs the APK: " +
        "bypasses PairIP's signature and Play licence checks, stops the native VM that SIGSEGVs on a " +
        "re-signed build, restores the 1552 PairIP string constants it would populate and restores " +
        "the 30 methods it virtualised (Unity activity lifecycle, services and SDK receivers/workers). " +
        "Specific to BitLife 3.29.0.",
    default = true
) {
    compatibleWith(COMPATIBILITY_BITLIFE)

    execute {
        fun hook(classType: String, name: String, returnType: String, parameters: List<String>, instructions: String) {
            Fingerprint(
                definingClass = classType,
                name = name,
                returnType = returnType,
                parameters = parameters
            ).method.addInstructions(0, instructions.trimIndent())
        }

        // --- Java gates ---------------------------------------------------------------
        hook("Lcom/pairip/SignatureCheck;", "verifyIntegrity", "V", listOf("Landroid/content/Context;"), "return-void")
        hook("Lcom/pairip/licensecheck/LicenseClient;", "checkLicense", "V", listOf("Landroid/content/Context;"), "return-void")

        // --- Native VM: never start it and never execute virtualised bytecode ----------
        hook("Lcom/pairip/StartupLauncher;", "launch", "V", emptyList(), "return-void")
        hook("Lcom/pairip/VMRunner;", "<clinit>", "V", emptyList(), "return-void")
        hook(
            "Lcom/pairip/VMRunner;", "invoke", "Ljava/lang/Object;",
            listOf("Ljava/lang/String;", "[Ljava/lang/Object;"),
            """
                const/4 v0, 0x0
                return-object v0
            """
        )

        // --- Reflection-virtualised methods: restore their original implementations -----
        val unity = "Lcom/unity3d/player/UnityPlayerActivity;"
        hook(unity, "onCreate", "V", listOf("Landroid/os/Bundle;"), SNIPPET_UNITY_ON_CREATE)
        hook(unity, "onDestroy", "V", emptyList(), SNIPPET_UNITY_ON_DESTROY)
        hook(unity, "onPause", "V", emptyList(), SNIPPET_UNITY_ONPAUSE)
        hook(unity, "onResume", "V", emptyList(), SNIPPET_UNITY_ONRESUME)
        hook(unity, "onStart", "V", emptyList(), SNIPPET_UNITY_ONSTART)
        hook(unity, "onStop", "V", emptyList(), SNIPPET_UNITY_ONSTOP)

        hook(
            "Lcom/google/android/gms/auth/api/signin/RevocationBoundService;", "onBind",
            "Landroid/os/IBinder;", listOf("Landroid/content/Intent;"), SNIPPET_REVOCATION_ON_BIND
        )
        val assetPacks = "Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;"
        hook(assetPacks, "onBind", "Landroid/os/IBinder;", listOf("Landroid/content/Intent;"), SNIPPET_ASSET_ON_BIND)
        hook(assetPacks, "onCreate", "V", emptyList(), SNIPPET_ASSET_ON_CREATE)
        hook(
            "Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;", "onCreate",
            "V", listOf("Landroid/os/Bundle;"), SNIPPET_SHORTCUT_ON_CREATE
        )

        // --- VMRunner-virtualised SDK methods outside com.pairip -----------------------
        val workResult = "Landroidx/work/ListenableWorker\$Result;"
        classDefForEach { classDef ->
            if (classDef.type.startsWith("Lcom/pairip/")) return@classDefForEach
            val callers = classDef.methods.filter { method ->
                method.implementation?.instructions?.any { instruction ->
                    val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.definingClass == "Lcom/pairip/VMRunner;" && ref.name == "invoke"
                } == true
            }
            if (callers.isEmpty()) return@classDefForEach
            val mutableClass = mutableClassDefBy(classDef.type)
            callers.forEach { caller ->
                val target = mutableClass.methods.firstOrNull {
                    it.name == caller.name && it.returnType == caller.returnType &&
                        it.parameterTypes.map { p -> p.toString() } == caller.parameterTypes.map { p -> p.toString() }
                } ?: return@forEach
                when (caller.returnType) {
                    "V" -> target.addInstructions(0, "return-void")
                    workResult -> target.addInstructions(
                        0,
                        """
                            invoke-static {}, Landroidx/work/ListenableWorker${'$'}Result;->success()Landroidx/work/ListenableWorker${'$'}Result;
                            move-result-object v0
                            return-object v0
                        """.trimIndent()
                    )
                    else -> error("Unexpected virtualised VMRunner caller ${classDef.type}->${caller.name} returns ${caller.returnType}")
                }
            }
        }

        // --- PairIP String pools: restore the values the native VM used to fill ---------
        classDefForEach { classDef ->
            val values = BITLIFE_3_29_0_PAIRIP_STRING_POOLS[classDef.type] ?: return@classDefForEach
            val mutableClass = mutableClassDefBy(classDef.type)
            mutableClass.staticFields.forEach { field ->
                val value = values[field.name] ?: return@forEach
                field.setInitialValue(MutableStringEncodedValue(ImmutableStringEncodedValue(value)))
            }
        }
    }
}

private val SNIPPET_UNITY_ON_CREATE =
    """
    const/4 v0, 0x1

    invoke-static {p0, v0}, Lcom/unity3d/player/UnityPlayerActivity;->requestWindowFeature${'$'}dTtM4FIZ(Lcom/unity3d/player/UnityPlayerActivity;I)Z

    invoke-static {p0, p1}, Lcom/unity3d/player/UnityPlayerActivity;->onCreate${'$'}1VsxbC22(Landroidx/fragment/app/FragmentActivity;Landroid/os/Bundle;)V

    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->getIntent${'$'}GoTzZa0X(Lcom/unity3d/player/UnityPlayerActivity;)Landroid/content/Intent;

    move-result-object p1

    const-string v0, "unity"

    invoke-static {p1, v0}, Lcom/unity3d/player/UnityPlayerActivity;->getStringExtra${'$'}r3NgdUvY(Landroid/content/Intent;Ljava/lang/String;)Ljava/lang/String;

    move-result-object p1

    invoke-static {p0, p1}, Lcom/unity3d/player/UnityPlayerActivity;->updateUnityCommandLineArguments${'$'}Jxe6vy59(Lcom/unity3d/player/UnityPlayerActivity;Ljava/lang/String;)Ljava/lang/String;

    move-result-object p1

    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->getIntent${'$'}Mc1OfMMw(Lcom/unity3d/player/UnityPlayerActivity;)Landroid/content/Intent;

    move-result-object v1

    invoke-static {v1, v0, p1}, Lcom/unity3d/player/UnityPlayerActivity;->putExtra${'$'}Tgy0n4li(Landroid/content/Intent;Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    new-instance p1, Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-direct {p1, p0, p0}, Lcom/unity3d/player/UnityPlayerForActivityOrService;-><init>(Landroid/content/Context;Lcom/unity3d/player/IUnityPlayerLifecycleEvents;)V

    iput-object p1, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {p1}, Lcom/unity3d/player/UnityPlayerActivity;->getFrameLayout${'$'}dXDrbfb0(Lcom/unity3d/player/UnityPlayerForActivityOrService;)Landroid/widget/FrameLayout;

    move-result-object p1

    invoke-static {p0, p1}, Lcom/unity3d/player/UnityPlayerActivity;->setContentView${'$'}4BCUDpIG(Lcom/unity3d/player/UnityPlayerActivity;Landroid/view/View;)V

    iget-object p1, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {p1}, Lcom/unity3d/player/UnityPlayerActivity;->getFrameLayout${'$'}nwdg0OKN(Lcom/unity3d/player/UnityPlayerForActivityOrService;)Landroid/widget/FrameLayout;

    move-result-object p1

    invoke-static {p1}, Lcom/unity3d/player/UnityPlayerActivity;->requestFocus${'$'}gsflrTuh(Landroid/widget/FrameLayout;)Z

    return-void
"""

private val SNIPPET_UNITY_ON_DESTROY =
    """
    iget-object v0, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {v0}, Lcom/unity3d/player/UnityPlayerActivity;->destroy${'$'}DXay90r7(Lcom/unity3d/player/UnityPlayerForActivityOrService;)V

    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->onDestroy${'$'}EVXSUY3i(Landroidx/fragment/app/FragmentActivity;)V

    return-void
"""

private val SNIPPET_UNITY_ONPAUSE =
    """
    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->onPause${'$'}tFoXDZwJ(Landroidx/fragment/app/FragmentActivity;)V

    iget-object v0, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {v0}, Lcom/unity3d/player/UnityPlayerActivity;->onPause${'$'}3s4J8zPL(Lcom/unity3d/player/UnityPlayerForActivityOrService;)V

    return-void
"""

private val SNIPPET_UNITY_ONRESUME =
    """
    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->onResume${'$'}pCtpxlAy(Landroidx/fragment/app/FragmentActivity;)V

    iget-object v0, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {v0}, Lcom/unity3d/player/UnityPlayerActivity;->onResume${'$'}rI9hvRIj(Lcom/unity3d/player/UnityPlayerForActivityOrService;)V

    return-void
"""

private val SNIPPET_UNITY_ONSTART =
    """
    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->onStart${'$'}IpZnf5Zz(Landroidx/fragment/app/FragmentActivity;)V

    iget-object v0, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {v0}, Lcom/unity3d/player/UnityPlayerActivity;->onStart${'$'}cCVuYDan(Lcom/unity3d/player/UnityPlayerForActivityOrService;)V

    return-void
"""

private val SNIPPET_UNITY_ONSTOP =
    """
    invoke-static {p0}, Lcom/unity3d/player/UnityPlayerActivity;->onStop${'$'}9XzW7CAs(Landroidx/fragment/app/FragmentActivity;)V

    iget-object v0, p0, Lcom/unity3d/player/UnityPlayerActivity;->mUnityPlayer:Lcom/unity3d/player/UnityPlayerForActivityOrService;

    invoke-static {v0}, Lcom/unity3d/player/UnityPlayerActivity;->onStop${'$'}Ey2SFL0u(Lcom/unity3d/player/UnityPlayerForActivityOrService;)V

    return-void
"""

private val SNIPPET_REVOCATION_ON_BIND =
    """
    const-string v0, "com.google.android.gms.auth.api.signin.RevocationBoundService.disconnect"

    invoke-static {p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->getAction${'$'}LFNqeTO0(Landroid/content/Intent;)Ljava/lang/String;

    move-result-object v1

    invoke-static {v0, v1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->equals${'$'}ht7GIQ4k(Ljava/lang/String;Ljava/lang/Object;)Z

    move-result v0

    const-string v1, "RevocationService"

    if-nez v0, :cond_rev_2e

    invoke-static {p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->getAction${'$'}LAwxtoGR(Landroid/content/Intent;)Ljava/lang/String;

    move-result-object v0

    const-string v2, "com.google.android.gms.auth.api.signin.RevocationBoundService.clearClientState"

    invoke-static {v2, v0}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->equals${'$'}C5PC4357(Ljava/lang/String;Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :cond_rev_1b

    goto :goto_rev_2e

    :cond_rev_1b
    invoke-static {p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->getAction${'$'}RB38noym(Landroid/content/Intent;)Ljava/lang/String;

    move-result-object p1

    invoke-static {p1}, Ljava/lang/String;->valueOf(Ljava/lang/Object;)Ljava/lang/String;

    move-result-object p1

    const-string v0, "Unknown action sent to RevocationBoundService: "

    invoke-static {v0, p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->concat${'$'}AIp6iIwJ(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;

    move-result-object p1

    invoke-static {v1, p1}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;)I

    const/4 p1, 0x0

    return-object p1

    :cond_rev_2e
    :goto_rev_2e
    const/4 v0, 0x2

    invoke-static {v1, v0}, Landroid/util/Log;->isLoggable(Ljava/lang/String;I)Z

    move-result v0

    if-eqz v0, :cond_rev_46

    invoke-static {p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->getAction${'$'}duzsfkmT(Landroid/content/Intent;)Ljava/lang/String;

    move-result-object p1

    invoke-static {p1}, Ljava/lang/String;->valueOf(Ljava/lang/Object;)Ljava/lang/String;

    move-result-object p1

    const-string v0, "RevocationBoundService handling "

    invoke-static {v0, p1}, Lcom/google/android/gms/auth/api/signin/RevocationBoundService;->concat${'$'}Wb3rfM8M(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;

    move-result-object p1

    invoke-static {v1, p1}, Landroid/util/Log;->v(Ljava/lang/String;Ljava/lang/String;)I

    :cond_rev_46
    new-instance p1, Lcom/google/android/gms/auth/api/signin/internal/zbt;

    invoke-direct {p1, p0}, Lcom/google/android/gms/auth/api/signin/internal/zbt;-><init>(Landroid/content/Context;)V

    return-object p1
"""

private val SNIPPET_ASSET_ON_BIND =
    """
    iget-object p1, p0, Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;->a:Lcom/google/android/play/core/assetpacks/b;

    return-object p1
"""

private val SNIPPET_ASSET_ON_CREATE =
    """
    invoke-static {p0}, Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;->onCreate${'$'}JDFYETm7(Landroid/app/Service;)V

    invoke-static {p0}, Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;->getApplicationContext${'$'}2dcDjeMs(Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;)Landroid/content/Context;

    move-result-object v0

    invoke-static {v0}, Lcom/google/android/play/core/assetpacks/d;->a(Landroid/content/Context;)Lcom/google/android/play/core/assetpacks/a;

    move-result-object v0

    invoke-static {v0, p0}, Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;->b${'$'}z328clyq(Lcom/google/android/play/core/assetpacks/a;Lcom/google/android/play/core/assetpacks/AssetPackExtractionService;)V

    return-void
"""

private val SNIPPET_SHORTCUT_ON_CREATE =
    """
    invoke-static {p0, p1}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->onCreate${'$'}vL5zYmTz(Landroid/app/Activity;Landroid/os/Bundle;)V

    invoke-static {p0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->getIntent${'$'}EuO3wWv2(Landroid/app/Activity;)Landroid/content/Intent;

    move-result-object p1

    invoke-static {p1}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->getAction${'$'}3shtswTP(Landroid/content/Intent;)Ljava/lang/String;

    move-result-object v0

    const-string v1, "identifier"

    invoke-static {p1, v1}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->getStringExtra${'$'}VQgWd2N1(Landroid/content/Intent;Ljava/lang/String;)Ljava/lang/String;

    move-result-object p1

    new-instance v1, Ljava/lang/StringBuilder;

    const-string v2, "Action : "

    invoke-direct {v1, v2}, Ljava/lang/StringBuilder;-><init>(Ljava/lang/String;)V

    invoke-static {v1, v0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->append${'$'}YQ8joqXP(Ljava/lang/StringBuilder;Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-static {v0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->toString${'$'}qmwQgs0c(Ljava/lang/StringBuilder;)Ljava/lang/String;

    move-result-object v0

    const-string v1, "AppShortcutsActivity"

    invoke-static {v1, v0}, Landroid/util/Log;->d(Ljava/lang/String;Ljava/lang/String;)I

    new-instance v0, Ljava/lang/StringBuilder;

    const-string v2, "Identifier : "

    invoke-direct {v0, v2}, Ljava/lang/StringBuilder;-><init>(Ljava/lang/String;)V

    invoke-static {v0, p1}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->append${'$'}nbxBTnZi(Ljava/lang/StringBuilder;Ljava/lang/String;)Ljava/lang/StringBuilder;

    move-result-object v0

    invoke-static {v0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->toString${'$'}2mZmVqnL(Ljava/lang/StringBuilder;)Ljava/lang/String;

    move-result-object v0

    invoke-static {v1, v0}, Landroid/util/Log;->d(Ljava/lang/String;Ljava/lang/String;)I

    invoke-static {p1}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcuts;->setLaunchedShortcut(Ljava/lang/String;)V

    invoke-static {p0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->launchMainActivity${'$'}4l2SSj5z(Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;)V

    invoke-static {p0}, Lcom/voxelbusters/essentialkit/appshortcuts/AppShortcutRedirectActivity;->finish${'$'}etLloiLb(Landroid/app/Activity;)V

    return-void
"""

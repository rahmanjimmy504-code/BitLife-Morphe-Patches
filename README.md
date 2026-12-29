# BitLife Morphe Patches

Morphe patches for **BitLife - Life Simulator** (`com.candywriter.bitlife`),
published as a **standalone bundle** in this repository: its own Gradle
build at the repository root, its own `.mpp` release assets (`v*` tags),
and its own `patches-bundle.json` / `patches-list.json` at the root. In
Morphe Manager, add this bundle separately from the Vector bundle:

- BitLife bundle JSON: `https://raw.githubusercontent.com/rahmanjimmy504-code/BitLife-Morphe-Patches/main/patches-bundle.json`

## Status — what 3.29.0 allows (and what it doesn't)

Analysis of the BitLife 3.29.0 XAPK (base APK + `config.arm64_v8a` +
`UnityDataAssetPack`) established the shape of this app:

- **All gameplay is native.** BitLife 3.29.0 is a Unity IL2CPP build:
  `libil2cpp.so` + `global-metadata.dat` hold the entire game — stats
  (Happiness/Health/Smarts/Looks/Karma), money, Bitizenship, and the
  premium flag (`_isPremium`, LiteDB-backed). The dex files contain **no
  game classes at all**, only bundled third-party SDKs. A smali patch
  therefore cannot implement a god-mode/mod menu (that would need a native
  IL2CPP mod, which is out of scope for this bundle format) and cannot flip
  the real premium flag.
- **Ads and billing are Java.** The C# layer drives ads through the Unity
  Ads facade and the LevelPlay (ironSource) mediation SDK, which fan out to
  AdMob, AppLovin MAX, InMobi, Bigo and others (Mintegral/Moloco/Pangle/
  Vungle/Chartboost run as mediation adapters). Purchases go through Google
  Play BillingClient before the native side consumes them.

Three patches ship against this reality, all pinned to **3.29.0** and all
best-effort per hook (a hook whose target is missing in a given build is
skipped rather than failing the patch):

### No ads

Neuters the public load/show entry points of the umbrella facades and the
direct SDKs — Unity Ads (`load`/`show`/`isReady`), LevelPlay interstitial /
rewarded / banner loaders and shows, AdMob interstitial & rewarded,
AppLovin MAX, InMobi, Bigo — so no ad is ever loaded or presented.
Mediation-adapter networks are covered transitively: with the umbrella
loaders blocked, their adapters are never invoked. If the game waits on a
load callback that never fires, it simply stays on its no-fill path.

### Premium unlock (experimental — may not take effect)

Fakes ownership at the Google Play Billing layer: `launchBillingFlow`
returns OK instantly, `queryPurchasesAsync` answers with fabricated
Bitizenship purchases (`bitizenship`, `bitizenshipv2sale*off`),
acknowledge/consume reply OK, and `Purchase` getters report an owned,
acknowledged subscription. **Caveat:** BitLife's entitlement decision is
native (`_isPremium` in IL2CPP, with Unity IAP receipt validation and
Google PairIP licensing libs present in the APK). If the native side
re-verifies the receipt, premium stays locked and this patch is a no-op in
effect — it exists because the Java layer is the only surface Morphe can
reach. Device testing decides.

### Bypass PairIP protection

Makes the patched (re-signed) APK survive Google PairIP, which otherwise
either throws `SignatureTamperedException`, shows the "get BitLife from
Google Play" `LicenseActivity`, or crashes natively (`SIGSEGV` inside
`libpairipcore.so`). It is enabled by default and targets the 3.29.0
(versionCode 1089) PairIP layout:

- returns early from `SignatureCheck.verifyIntegrity(Context)` and
  `LicenseClient.checkLicense(Context)`;
- stops the native VM before it runs (`StartupLauncher.launch()` and
  `VMRunner.<clinit>()` become no-ops, `VMRunner.invoke()` returns null);
- restores the real values of the **32 PairIP String-pool classes**
  (1552 fields) that the native VM used to populate — recovered from a
  heap dump of the untouched Play-signed 3.29.0 build;
- restores the implementations of the **10 reflection-virtualised
  methods** (the six `UnityPlayerActivity` lifecycle callbacks,
  `AppShortcutRedirectActivity.onCreate`, both
  `AssetPackExtractionService` callbacks and
  `RevocationBoundService.onBind`) and neutralises the **20
  VMRunner-virtualised SDK methods** (18 void `onReceive`/`onHandleWork`
  receivers become no-ops; the two WorkManager `doWork` methods return
  `Result.success()`).

The pool values are baked in for 3.29.0; if a future BitLife update
changes the R8 names, regenerate them from a heap dump of the new original
build. No root, Shizuku, LSPatch or universal PairIP patch is needed.

> Re-signing note: before this patch existed, Morphe Manager re-signing
> made PairIP react (see above). Apply **Bypass PairIP protection**
> together with the other BitLife patches.

## Building

```bash
./gradlew buildAndroid generatePatchesList
```

## Releasing

`.github/workflows/bitlife.yml`: pushes/PRs touching the bundle sources
(`patches/**`, `settings.gradle.kts`, `build.gradle.kts`,
`gradle.properties`, `gradle/**`, `extensions/**`) only verify the build.
Publishing is manual (`workflow_dispatch`, optional version input;
default is `version` in `gradle.properties`). The workflow builds the
bundle, creates the `v<version>` GitHub release with the `.mpp`
asset, and commits the updated `patches-bundle.json` / `patches-list.json`
(`[skip ci]`).
